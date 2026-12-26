/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.cache;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smile.deep.CUDA;
import smile.deep.tensor.Device;
import smile.deep.tensor.Index;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.Tuple2;

/**
 * Physical KV-cache memory pool backed by a {@link RadixCache} for
 * prefix-sharing across requests.
 *
 * <p>On CUDA, sizing follows SGLang {@code --mem-fraction-static} ({@code y}):
 * <pre>
 *   staticBudget   = totalGpuMemory × y          // weights + static pools + KV
 *   dynamicReserve = totalGpuMemory × (1 − y)    // activations / temps (left free)
 *   kvBudget       = staticBudget − memoryAlreadyUsed
 *   numSlots       = min(kvBudget / bytesPerToken, maxBatchSize × maxSeqLen)
 * </pre>
 * Call {@link #allocate} only after model weights (and any other static pools
 * such as DeltaNet state) are on device so {@code memoryAlreadyUsed} is correct.
 *
 * <p>Slot indices are managed as fixed-size pages. The embedded
 * {@link RadixCache} maps token prefixes to those indices so that shared
 * system prompts and conversation history can be reused without recomputation.
 * Attention layers write and read activations through {@link #put} /
 * {@link #get} using a per-request slot map established by
 * {@link #bindRequests} or {@link #bindWithPrefix}.
 *
 * <p>The pool is static: bind claims free pages only and never grows the
 * underlying buffers. When the requested capacity exceeds free pages (after
 * radix eviction), bind clamps to what is available. Generation should stop
 * at {@link #requestCapacity()} and return partial results rather than
 * allocating more KV.
 *
 * @author Haifeng Li
 * @see RadixCache
 */
public class KvCachePool implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(KvCachePool.class);

    /** Default page size (tokens per allocation unit). */
    public static final int DEFAULT_PAGE_SIZE = 16;

    /** Number of transformer layers. */
    final int numLayers;
    /** Total number of token slots in the pool. */
    final int numSlots;
    /** Number of key/value attention heads. */
    final int numKvHeads;
    /** Dimension of each attention head. */
    final int headDim;
    /** Tokens per page. */
    final int pageSize;
    /** Element dtype of the cache buffers. */
    final ScalarType dtype;
    /** Device hosting the buffers. */
    final Device device;
    /**
     * When {@link #dtype} is FP8, per-pool scales for K/V (running absmax).
     * BF16/FP16 pools leave these at {@code 1.0}.
     */
    private float kScale = 1.0f;
    private float vScale = 1.0f;
    /**
     * Dtype used when dequantizing FP8 KV for torch_native / FlashInfer compute
     * (BF16 on Ampere+, else FP16).
     */
    private final ScalarType computeDtype;

    /** Key buffer shaped {@code [numLayers, numSlots, numKvHeads, headDim]}. */
    final Tensor kCache;
    /** Value buffer shaped {@code [numLayers, numSlots, numKvHeads, headDim]}. */
    final Tensor vCache;

    /** Free page indices (each page covers {@link #pageSize} consecutive slots). */
    final ArrayDeque<Integer> freePages = new ArrayDeque<>();

    /** Radix tree mapping token prefixes to pool slot indices. */
    final RadixCache radix;

    /**
     * Per-batch-item slot map (SGLang {@code req_to_token}):
     * {@code requestSlots[b][pos]} is the pool slot for token position {@code pos}.
     * {@code null} when no request is bound.
     *
     * <p>In multi-request mode this is the active step batch set by
     * {@link #activateStep}; in exclusive {@link #bindRequests}/
     * {@link #bindWithPrefix} mode it holds the single legacy binding.
     */
    private long[][] requestSlots;
    /**
     * Capacity (slots) reserved for the active step: min row length when
     * multi-request capacities differ; exact capacity for legacy bind.
     */
    private int requestCapacity;
    /**
     * Page-aligned matched prefix length for legacy {@link #bindWithPrefix}.
     * Zero for contiguous {@link #bindRequests}. Unused in multi-request mode
     * (see {@link RequestBinding#matchedPrefixLen}).
     */
    private int matchedPrefixLen;
    /**
     * Slots allocated privately for the legacy exclusive request (suffix +
     * decode headroom). Not owned by the radix tree until
     * {@link #finishRequest} inserts them. Unused in multi-request mode.
     */
    private long[] privateSlots;
    /** Radix node locked for the legacy in-flight prefix match; {@code null} if none. */
    private RadixTreeNode lockedNode;
    /** When {@code false}, {@link #bindWithPrefix} falls back to contiguous bind. */
    private volatile boolean prefixReuseEnabled = true;

    /**
     * Multi-request bindings for continuous batching Instant Eviction.
     * Exclusive {@link #bindRequests}/{@link #bindWithPrefix} clear this map.
     */
    private final Map<Integer, RequestBinding> bindings = new LinkedHashMap<>();
    /** Next id returned by {@link #bindRequest}; starts at 1. */
    private final AtomicInteger nextRequestId = new AtomicInteger(1);
    /**
     * Request ids currently copied into {@link #requestSlots} by
     * {@link #activateStep}; {@code null} in exclusive legacy mode.
     */
    private int[] activeRequestIds;

    /**
     * Per-request binding state for multi-request continuous batching.
     *
     * @param slots             slot map ({@code slots[pos]} → pool index).
     * @param capacity          reserved slots for this request.
     * @param matchedPrefixLen  page-aligned matched prefix length.
     * @param privateSlots      privately allocated suffix/decode slots.
     * @param lockedNode        locked radix node, or {@code null}.
     */
    private record RequestBinding(
            long[] slots,
            int capacity,
            int matchedPrefixLen,
            long[] privateSlots,
            RadixTreeNode lockedNode) {}

    /** Lazily allocated FlashInfer workspace for this pool's device. */
    private smile.llm.attention.FlashInferWorkspace flashInferWorkspace;

    /**
     * Step-scoped FlashInfer CSR metadata built once per {@link #activateStep}
     * forward pass. Borrowers must not close; cleared on the next
     * {@link #activateStep} or {@link #clearStepFlashInferMetadata}.
     */
    private FlashInferKvMetadata stepFlashInferMeta;
    /** Uniform cache length when {@link #stepFlashInferMeta} is uniform; else {@code -1}. */
    private int stepFlashInferUniformLen = -1;
    /** Per-row cache lengths when ragged; {@code null} when uniform. */
    private int[] stepFlashInferLengths;

    /** When true, B=1 decode uses a stable GPU KV index buffer for CUDA graph capture. */
    private boolean decodeGraphBuffers;
    /** Counts the times the FlashInfer decode plan was dropped. */
    private long flashInferPlanEpoch;
    /** Reused KV slot index {@code [1]} for graph decode {@link #put}. */
    private Tensor decodeKvIndexBuf;

    /**
     * When true, the multi-token MTP verify forward uses a stable
     * {@code [batch*windowLen]} GPU KV index buffer for CUDA graph capture
     * (SMILE_VERIFY_CUDA_GRAPH). Independent of {@link #decodeGraphBuffers}:
     * different buffer shape, different call sites, must never cross-
     * contaminate the decode graph path.
     */
    private boolean verifyGraphBuffers;
    /** Fixed-address CSR for the verify CUDA graph (rewritten in place each round). */
    /**
     * Fixed-address FlashInfer page tables of the decode CUDA graphs, one per batch size. A captured graph keeps
     * reading the addresses it was captured with, so these are never freed or moved (the per-step metadata is
     * released by every {@link #activateStep}); only their contents are refreshed before each replay.
     */
    private final Map<Integer, FlashInferKvMetadata> decodeGraphMeta = new java.util.HashMap<>();
    /** Batch size and page count of the last decode graph step, which the cached decode plan depends on. */
    private int decodeGraphBatch = -1;
    private int decodeGraphPages = -1;
    private FlashInferKvMetadata verifyGraphMeta;
    private int verifyGraphMetaBatch = -1;
    private int verifyGraphMetaCapacityPages = -1;
    private boolean verifyGraphMetaRealloc;
    /**
     * True only while an MTP verify-window forward runs: lets small multi-token
     * attention calls use FlashInfer's paged prefill kernel eagerly. Ordinary
     * prefill (including tiny chunk tails) must keep the generic path so its
     * numerics stay bit-identical to plain decode's.
     */
    private volatile boolean verifyWindowKernel;
    /** Reused flat KV slot index {@code [batch*windowLen]} for graph verify {@link #put}. */
    private Tensor verifyKvIndexBuf;
    /** Reused query-side CSR {@code [batch+1]} for the graph verify kernel; rebuilt only on a {@code (batch,windowLen)} bucket change. */
    /**
     * Query-side CSR tensors, one per {@code (batch, windowLen)} shape, never freed or replaced
     * while the pool lives. A captured verify graph bakes the address of the one it used, so
     * building a different shape (a batched round after a single-request round) must not
     * release it. Tiny (batch+1 ints each) and bounded by the distinct shapes ever used.
     */
    private final Map<Long, Tensor> verifyQoIndptrBufs = new java.util.HashMap<>();

    /** Scratch slot indices for next-bucket graph prefetch (isolated from live requests). */
    private long[] prefetchSlots;
    /** Saved step metadata while a prefetch forward runs. */
    private FlashInferKvMetadata prefetchSavedMeta;
    private int prefetchSavedUniformLen = -1;
    private int[] prefetchSavedLengths;

    /** Cumulative prompt tokens seen by {@link #bindWithPrefix} (full length). */
    private final AtomicLong prefixPromptTokens = new AtomicLong();
    /** Cumulative matched prefix tokens from {@link #bindWithPrefix}. */
    private final AtomicLong prefixMatchTokens = new AtomicLong();
    /** Cumulative tokens inserted into the radix tree. */
    private final AtomicLong prefixInsertTokens = new AtomicLong();
    /** Cumulative tokens reclaimed by radix eviction. */
    private final AtomicLong prefixEvictTokens = new AtomicLong();

    /**
     * Result of SGLang-style static KV budget arithmetic (testable without CUDA).
     *
     * @param total          device total memory bytes.
     * @param used           bytes already held (typically weights + DeltaNet).
     * @param staticBudget   {@code total × memFraction}.
     * @param kvBudget       bytes available for KV ({@code staticBudget − used}).
     * @param dynamicReserve {@code total − staticBudget}.
     * @param numSlots       page-aligned slot count after context cap.
     * @param maxUsefulSlots {@code maxBatchSize × maxSeqLen} page-aligned.
     */
    public record StaticKvBudget(
            long total,
            long used,
            long staticBudget,
            long kvBudget,
            long dynamicReserve,
            int numSlots,
            int maxUsefulSlots) {}

    /**
     * Constructor.
     *
     * @param numLayers  number of transformer layers.
     * @param numSlots   total token slots (must be a multiple of {@code pageSize}).
     * @param numKvHeads number of KV heads.
     * @param headDim    head embedding dimension.
     * @param pageSize   tokens per page.
     * @param device     compute device.
     * @param dtype      element dtype.
     */
    public KvCachePool(int numLayers, int numSlots, int numKvHeads, int headDim,
                       int pageSize, Device device, ScalarType dtype) {
        if (numLayers < 1) throw new IllegalArgumentException("numLayers must be >= 1");
        if (numSlots < 1) throw new IllegalArgumentException("numSlots must be >= 1");
        if (numKvHeads < 1) throw new IllegalArgumentException("numKvHeads must be >= 1");
        if (headDim < 1) throw new IllegalArgumentException("headDim must be >= 1");
        if (pageSize < 1) throw new IllegalArgumentException("pageSize must be >= 1");
        if (numSlots % pageSize != 0) {
            throw new IllegalArgumentException("numSlots must be a multiple of pageSize");
        }

        this.numLayers = numLayers;
        this.numSlots = numSlots;
        this.numKvHeads = numKvHeads;
        this.headDim = headDim;
        this.pageSize = pageSize;
        this.device = device;
        this.dtype = dtype;
        this.computeDtype = resolveComputeDtype(device, dtype);
        if (smile.llm.quant.Fp8KvCodec.isFp8(dtype) && !device.isCUDA()) {
            throw new IllegalArgumentException("FP8 KV cache requires a CUDA device");
        }
        this.radix = new RadixCache(pageSize);

        // Allocate K/V directly on the target device (zeros have no content to copy).
        var options = new Tensor.Options().device(device).dtype(dtype).requireGradients(false);
        Tensor k = Tensor.zeros(options, numLayers, numSlots, numKvHeads, headDim);
        Tensor v = Tensor.zeros(options, numLayers, numSlots, numKvHeads, headDim);
        // Long-lived pool buffers must not be owned by a transient AutoScope.
        k.detachFromScopes();
        v.detachFromScopes();

        if (device.isCUDA() && (!k.device().isCUDA() || !v.device().isCUDA())) {
            String msg = String.format(
                    "KvCachePool failed to allocate on CUDA (requested=%s, k=%s, v=%s)",
                    device, k.device(), v.device());
            k.close();
            v.close();
            throw new IllegalStateException(msg);
        }
        this.kCache = k;
        this.vCache = v;

        int numPages = numSlots / pageSize;
        for (int p = 0; p < numPages; p++) {
            freePages.addLast(p);
        }

        long kBytes = smile.torch.Native.nbytes(kCache);
        long vBytes = smile.torch.Native.nbytes(vCache);
        logger.info("KvCachePool: layers={}, slots={}, kvHeads={}, headDim={}, pageSize={}, "
                        + "dtype={}, computeDtype={}, device={}, kCache.device={}, footprintMiB={}",
                numLayers, numSlots, numKvHeads, headDim, pageSize, dtype, computeDtype, device,
                kCache.device(), (kBytes + vBytes) / (1024 * 1024));
        if (smile.llm.quant.Fp8KvCodec.isFp8(dtype)) {
            logger.info("KvCachePool: FP8 KV enabled (~2× capacity vs BF16 for same pool bytes); "
                    + "attention dequants to {}", computeDtype);
        }
    }

    private static ScalarType resolveComputeDtype(Device device, ScalarType cacheDtype) {
        // Match KV store dtype when it is already a compute-capable float.
        if (cacheDtype == ScalarType.Half || cacheDtype == ScalarType.BFloat16
                || cacheDtype == ScalarType.Float) {
            return cacheDtype;
        }
        if (device != null && device.isCUDA() && Tensor.isBF16Supported()) {
            return ScalarType.BFloat16;
        }
        return ScalarType.Half;
    }

    /**
     * Returns the K-scale used for FP8 store.
     *
     * @return K-scale used for FP8 store (1.0 when not FP8).
     */
    public float kScale() {
        return kScale;
    }

    /**
     * Returns the V-scale used for FP8 store.
     *
     * @return V-scale used for FP8 store (1.0 when not FP8).
     */
    public float vScale() {
        return vScale;
    }

    /**
     * Returns the dtype used when dequantizing FP8 KV for attention.
     *
     * @return dtype used when dequantizing FP8 KV for attention.
     */
    public ScalarType computeDtype() {
        return computeDtype;
    }

    /**
     * Estimates the SGLang {@code mem-fraction-static} KV slot budget for one device
     * without allocating the backing tensors. Useful in multi-GPU tensor-parallel setups
     * where asymmetric auxiliary components (vision tower, DSpark draft) leave different
     * amounts of free VRAM on different ranks: call this on every rank, take the minimum
     * via {@link #uniformSlots(int[], int)}, and pass the result to
     * {@link #allocateSlots(KvCacheLayout, int, Device, ScalarType, int)}.
     *
     * @param layout      family-agnostic cache layout.
     * @param device      compute device.
     * @param dtype       cache element dtype.
     * @param memFraction static-region fraction of total GPU memory ({@code (0, 1]}).
     * @param pageSize    tokens per page.
     * @return estimated budget and page-aligned slot count.
     */
    public static StaticKvBudget estimateBudget(KvCacheLayout layout, Device device, ScalarType dtype,
                                                double memFraction, int pageSize) {
        if (memFraction <= 0 || memFraction > 1) {
            throw new IllegalArgumentException("memFraction must be in (0, 1]: " + memFraction);
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1");
        }

        int dtypeBytes = elementSize(dtype);
        long bytesPerToken = 2L * layout.numLayers() * layout.numKvHeads()
                * layout.headDim() * dtypeBytes;

        if (device.isCUDA()) {
            device.emptyCache();
            int index = device.index();
            // Use one cudaMemGetInfo snapshot for both free and total so the
            // SGLang used = total - free arithmetic is internally consistent.
            long[] mem = smile.torch.Native.cudaMemGetInfo(index);
            long free = mem[0];
            long total = mem[1] > 0 ? mem[1] : CUDA.totalMemory(index);
            if (total <= 0) {
                throw new IllegalStateException("CUDA totalMemory returned " + total
                        + " for device " + index);
            }
            if (free < 0 || free > total) {
                throw new IllegalStateException(String.format(
                        "CUDA memory info inconsistent: free=%d total=%d device=%d",
                        free, total, index));
            }
            StaticKvBudget budget = computeStaticKvBudget(
                    total, free, memFraction, bytesPerToken, pageSize,
                    layout.maxBatchSize(), layout.maxSeqLen());
            logger.info("KV static budget on {}: total={}, used={}, staticBudget={} "
                            + "(fraction={}), kvBudget={}, dynamicReserve={}, slots={}, "
                            + "maxUsefulSlots={}",
                    device, budget.total(), budget.used(), budget.staticBudget(), memFraction,
                    budget.kvBudget(), budget.dynamicReserve(), budget.numSlots(),
                    budget.maxUsefulSlots());
            if (budget.numSlots() < budget.maxUsefulSlots()) {
                logger.warn("KV cache budget on {} yields {} slots < configured maxBatchSize*maxSeqLen={}; "
                                + "long contexts may fail at bind. Lower smile.chat.max-seq-len "
                                + "or raise smile.chat.mem-fraction-static.",
                        device, budget.numSlots(), budget.maxUsefulSlots());
            } else if (budget.kvBudget() > (long) budget.maxUsefulSlots() * bytesPerToken) {
                logger.info("KV cache slots on {} capped at maxBatchSize*maxSeqLen={} "
                                + "({} bytes of static KV budget unused)",
                        device, budget.maxUsefulSlots(),
                        budget.kvBudget() - (long) budget.maxUsefulSlots() * bytesPerToken);
            }
            return budget;
        }
        // CPU fallback: size to maxBatchSize × maxSeqLen (tests / CPU inference).
        long budget = bytesPerToken * layout.maxBatchSize() * layout.maxSeqLen();
        SlotCount sc = slotsFromBudget(budget, bytesPerToken, pageSize,
                layout.maxBatchSize(), layout.maxSeqLen());
        return new StaticKvBudget(budget, 0L, budget, budget, 0L, sc.numSlots(), sc.maxUsefulSlots());
    }

    /**
     * Computes the largest uniform, page-aligned slot count that fits on every TP rank.
     *
     * @param perRankSlots estimated slot counts per rank (non-empty).
     * @param pageSize     tokens per page ({@code >= 1}).
     * @return uniform page-aligned slot count ({@code min(perRankSlots)} rounded down to a multiple of {@code pageSize}).
     */
    public static int uniformSlots(int[] perRankSlots, int pageSize) {
        if (perRankSlots == null || perRankSlots.length == 0) {
            throw new IllegalArgumentException("perRankSlots must be non-empty");
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1");
        }
        int minSlots = Integer.MAX_VALUE;
        for (int slots : perRankSlots) {
            if (slots < minSlots) {
                minSlots = slots;
            }
        }
        int aligned = (minSlots / pageSize) * pageSize;
        if (aligned < pageSize) {
            throw new IllegalStateException(String.format(
                    "Uniform KV cache slot count too small across ranks: minSlots=%d pageSize=%d (perRank=%s)",
                    minSlots, pageSize, Arrays.toString(perRankSlots)));
        }
        return aligned;
    }

    /**
     * Allocates a pool with an explicit slot count (aligned down to a multiple of {@code pageSize}).
     *
     * @param layout   family-agnostic cache layout.
     * @param numSlots desired number of token slots.
     * @param device   compute device.
     * @param dtype    cache element dtype.
     * @param pageSize tokens per page.
     * @return the allocated pool.
     */
    public static KvCachePool allocateSlots(KvCacheLayout layout, int numSlots, Device device,
                                            ScalarType dtype, int pageSize) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1");
        }
        int aligned = (numSlots / pageSize) * pageSize;
        if (aligned < pageSize) {
            throw new IllegalArgumentException(
                    "numSlots (" + numSlots + ") must be at least one page (" + pageSize + ")");
        }
        KvCachePool pool = new KvCachePool(layout.numLayers(), aligned, layout.numKvHeads(),
                layout.headDim(), pageSize, device, dtype);
        if (device.isCUDA()) {
            try {
                long[] mem = smile.torch.Native.cudaMemGetInfo(device.index());
                logger.info("KV allocate done on {}: freeMiB={}, totalMiB={}",
                        device, mem[0] / (1024 * 1024), mem[1] / (1024 * 1024));
            } catch (RuntimeException e) {
                logger.debug("Post-KV cudaMemGetInfo failed: {}", e.toString());
            }
        }
        return pool;
    }

    /**
     * Allocates a pool using SGLang {@code mem-fraction-static} semantics.
     *
     * <p>Call this <em>after</em> model weights (and other static buffers) are
     * loaded. On CUDA, {@code memFraction} is applied to <em>total</em> device
     * memory; KV receives whatever remains inside that static region.
     *
     * @param layout      family-agnostic cache layout.
     * @param device      compute device.
     * @param dtype       cache element dtype (typically the model weight dtype).
     * @param memFraction static-region fraction of total GPU memory ({@code (0, 1]}).
     * @param pageSize    tokens per page.
     * @return the allocated pool.
     */
    public static KvCachePool allocate(KvCacheLayout layout, Device device, ScalarType dtype,
                                       double memFraction, int pageSize) {
        StaticKvBudget budget = estimateBudget(layout, device, dtype, memFraction, pageSize);
        return allocateSlots(layout, budget.numSlots(), device, dtype, pageSize);
    }

    /**
     * Computes SGLang-style KV slot budget from device memory readings.
     *
     * @param total         total device memory bytes.
     * @param free          free device memory bytes (after {@code emptyCache}).
     * @param memFraction   static-region fraction {@code y}.
     * @param bytesPerToken bytes for one token of K+V across all layers.
     * @param pageSize      tokens per page.
     * @param maxBatchSize  configured max batch.
     * @param maxSeqLen     configured max sequence length.
     * @return budget breakdown and slot count.
     */
    public static StaticKvBudget computeStaticKvBudget(
            long total, long free, double memFraction, long bytesPerToken, int pageSize,
            int maxBatchSize, int maxSeqLen) {
        if (total <= 0) throw new IllegalArgumentException("total must be > 0");
        if (free < 0 || free > total) {
            throw new IllegalArgumentException("free must be in [0, total]");
        }
        if (memFraction <= 0 || memFraction > 1) {
            throw new IllegalArgumentException("memFraction must be in (0, 1]");
        }
        if (bytesPerToken < 1) throw new IllegalArgumentException("bytesPerToken must be >= 1");
        if (pageSize < 1) throw new IllegalArgumentException("pageSize must be >= 1");

        long used = total - free;
        long staticBudget = (long) (total * memFraction);
        long dynamicReserve = total - staticBudget;
        // Soft margin beyond (1−y): keep a little extra free for activation spikes
        // (Qwen DeltaNet / logits). Idle ~6GiB on 40GB/y=0.85 stays the main reserve.
        long softMargin = Math.min(1L << 30, Math.max(512L << 20, total / 40));
        long kvBudget = staticBudget - used - softMargin;
        if (kvBudget < bytesPerToken * (long) pageSize) {
            // Fall back to pure SGLang budget if soft margin does not fit.
            kvBudget = staticBudget - used;
        }
        if (kvBudget < bytesPerToken * (long) pageSize) {
            throw new IllegalStateException(String.format(
                    "KV static budget too small: staticBudget=%d used=%d kvBudget=%d "
                            + "(need at least one page = %d bytes). Lower weights/static pools "
                            + "or raise smile.chat.mem-fraction-static.",
                    staticBudget, used, kvBudget, bytesPerToken * pageSize));
        }

        var slots = slotsFromBudget(kvBudget, bytesPerToken, pageSize, maxBatchSize, maxSeqLen);
        return new StaticKvBudget(total, used, staticBudget, kvBudget, dynamicReserve,
                slots.numSlots(), slots.maxUsefulSlots());
    }

    /**
     * Converts a byte budget into page-aligned slots, capped at
     * {@code maxBatchSize × maxSeqLen}.
     *
     * @param kvBudgetBytes bytes available for KV buffers.
     * @param bytesPerToken bytes for one token of K+V across all layers.
     * @param pageSize      tokens per page.
     * @param maxBatchSize  configured max batch.
     * @param maxSeqLen     configured max sequence length.
     * @return page-aligned slot count and the context cap.
     */
    static SlotCount slotsFromBudget(long kvBudgetBytes, long bytesPerToken, int pageSize,
                                     int maxBatchSize, int maxSeqLen) {
        int fromBudget = (int) Math.min(Integer.MAX_VALUE,
                Math.max(pageSize, kvBudgetBytes / bytesPerToken));
        fromBudget = (fromBudget / pageSize) * pageSize;
        if (fromBudget < pageSize) {
            fromBudget = pageSize;
        }

        long maxUsefulLong = (long) maxBatchSize * (long) maxSeqLen;
        int maxUsefulSlots = (int) Math.min(Integer.MAX_VALUE, Math.max(pageSize, maxUsefulLong));
        maxUsefulSlots = ((maxUsefulSlots + pageSize - 1) / pageSize) * pageSize;

        return new SlotCount(Math.min(fromBudget, maxUsefulSlots), maxUsefulSlots);
    }

    /**
     * Page-aligned slot count after applying the context cap.
     *
     * @param numSlots       slots to allocate.
     * @param maxUsefulSlots {@code maxBatchSize × maxSeqLen} page-aligned.
     */
    record SlotCount(int numSlots, int maxUsefulSlots) {}

    /**
     * Allocates a pool with {@link #DEFAULT_PAGE_SIZE}.
     *
     * @param layout      family-agnostic cache layout.
     * @param device      compute device.
     * @param dtype       cache element dtype.
     * @param memFraction static-region fraction of total GPU memory.
     * @return the allocated pool.
     */
    public static KvCachePool allocate(KvCacheLayout layout, Device device, ScalarType dtype,
                                       double memFraction) {
        return allocate(layout, device, dtype, memFraction, DEFAULT_PAGE_SIZE);
    }

    /**
     * Creates a small float32 pool sized to {@code maxBatchSize × maxSeqLen} for unit tests.
     *
     * @param layout cache layout.
     * @param device compute device.
     * @return the test pool.
     */
    public static KvCachePool forTesting(KvCacheLayout layout, Device device) {
        return forTesting(layout, device, ScalarType.Float);
    }

    /**
     * Creates a small pool sized to {@code maxBatchSize × maxSeqLen}, for a model
     * built without a static memory budget. On a GPU the element type has to be
     * the model's compute type, or attention rejects the mix of query and key.
     *
     * @param layout cache layout.
     * @param device compute device.
     * @param dtype  element type.
     * @return the pool.
     */
    public static KvCachePool forTesting(KvCacheLayout layout, Device device, ScalarType dtype) {
        int pageSize = 1;
        int numSlots = layout.maxBatchSize() * layout.maxSeqLen();
        return new KvCachePool(layout.numLayers(), numSlots, layout.numKvHeads(), layout.headDim(),
                pageSize, device, dtype);
    }

    /**
     * Creates a small fixed-size pool sized to {@code maxBatchSize × maxSeqLen}
     * (page-aligned) for the MTP draft head's own short-lived, per-round KV
     * cache. Unlike the main model's {@link #allocate}, this is not sized by
     * a fraction of free device memory — the draft window is tiny and fixed —
     * but it must still use the model's real KV cache dtype and page size,
     * not {@link #forTesting}'s CPU-unit-test-only defaults (float32, page
     * size 1): a production batched draft step (multiple concurrent requests'
     * MTP rounds sharing one FlashInfer decode call) crashed with an illegal
     * memory access until this matched the main pool's real dtype/page size.
     *
     * @param layout   cache layout.
     * @param device   compute device.
     * @param dtype    element dtype (the model's real KV cache dtype).
     * @param pageSize tokens per page (the model's real KV cache page size).
     * @return the MTP pool.
     */
    public static KvCachePool forMtp(KvCacheLayout layout, Device device, ScalarType dtype, int pageSize) {
        int perRequest = ((layout.maxSeqLen() + pageSize - 1) / pageSize) * pageSize;
        int numSlots = layout.maxBatchSize() * perRequest;
        return new KvCachePool(layout.numLayers(), numSlots, layout.numKvHeads(), layout.headDim(),
                pageSize, device, dtype);
    }

    /**
     * Creates the MTP draft head's <em>persistent</em>, request-bound KV pool
     * (one logical sequence history per bound request, like the main pool but
     * for the draft layer(s) only). Slot count mirrors the main pool's
     * ({@code wantSlots}) so any request the main pool can hold fits here,
     * capped to half of the currently free device memory so it can never
     * starve the working set. Prefix reuse is off (the draft history is
     * rebuilt from hidden states, not from radix pages).
     *
     * @param layout    MTP cache layout (draft layers / local KV heads / head dim).
     * @param device    compute device.
     * @param dtype     element dtype (the model's real KV cache dtype).
     * @param pageSize  tokens per page (the main pool's page size).
     * @param wantSlots desired slot count (typically the main pool's {@link #numSlots()}).
     * @return the MTP history pool.
     * @throws IllegalStateException if not even one page fits.
     */
    public static KvCachePool forMtpHistory(KvCacheLayout layout, Device device, ScalarType dtype,
                                            int pageSize, int wantSlots) {
        long bytesPerSlot = 2L * layout.numLayers() * layout.numKvHeads()
                * layout.headDim() * elementSize(dtype);
        long slots = wantSlots;
        if (device.isCUDA()) {
            try {
                long free = smile.torch.Native.cudaMemGetInfo(device.index())[0];
                slots = Math.min(slots, (long) (free * 0.5 / bytesPerSlot));
            } catch (RuntimeException e) {
                // keep wantSlots
            }
        }
        slots = slots / pageSize * pageSize;
        if (slots < pageSize) {
            throw new IllegalStateException("not enough free memory for the MTP history KV pool");
        }
        KvCachePool pool = new KvCachePool(layout.numLayers(), (int) slots, layout.numKvHeads(),
                layout.headDim(), pageSize, device, dtype);
        pool.setPrefixReuseEnabled(false);
        return pool;
    }

    /**
     * Returns the embedded radix tree used for prefix sharing.
     * @return the radix tree.
     */
    public RadixCache radix() {
        return radix;
    }

    /**
     * Returns the number of transformer layers covered by this pool.
     * @return layer count.
     */
    public int numLayers() {
        return numLayers;
    }

    /**
     * Returns the total number of token slots.
     * @return slot count.
     */
    public int numSlots() {
        return numSlots;
    }

    /**
     * Returns the number of free pages.
     * @return free page count.
     */
    public int freePages() {
        return freePages.size();
    }

    /**
     * Returns the number of free token slots ({@code freePages × pageSize}).
     * @return free slot count.
     */
    public int freeSlots() {
        return freePages.size() * pageSize;
    }

    /**
     * Returns the page size in tokens.
     * @return tokens per page.
     */
    public int pageSize() {
        return pageSize;
    }

    /**
     * Enables stable-address KV index tensors for batch-1 CUDA graph decode.
     *
     * @param enabled {@code true} during graph capture / replay forwards.
     */
    public void setDecodeGraphBuffers(boolean enabled) {
        decodeGraphBuffers = enabled;
    }

    /**
     * Returns whether decode CUDA-graph fixed buffers are active for this step.
     *
     * @return whether decode CUDA-graph fixed buffers are active for this step.
     */
    public boolean decodeGraphBuffers() {
        return decodeGraphBuffers;
    }

    /**
     * Enables stable-address KV index/CSR tensors for the MTP window-verify
     * CUDA graph. Independent of {@link #setDecodeGraphBuffers}.
     *
     * @param enabled {@code true} during verify graph capture / replay forwards.
     */
    public void setVerifyGraphBuffers(boolean enabled) {
        verifyGraphBuffers = enabled;
    }

    /**
     * Enables or disables eager FlashInfer prefill attention for verify windows.
     *
     * @param enabled whether a verify-window forward is in progress.
     */
    public void setVerifyWindowKernel(boolean enabled) {
        verifyWindowKernel = enabled;
    }

    /**
     * Returns whether a verify-window forward is in progress (see {@link #setVerifyWindowKernel}).
     *
     * @return {@code true} during a verify-window forward.
     */
    public boolean verifyWindowKernel() {
        return verifyWindowKernel;
    }

    /**
     * Returns whether verify CUDA-graph fixed buffers are active for this step.
     *
     * @return whether verify CUDA-graph fixed buffers are active for this step.
     */
    public boolean verifyGraphBuffers() {
        return verifyGraphBuffers;
    }

    /**
     * KV page count for a uniform cache length (CUDA graph bucket key).
     *
     * @param length inclusive cached token count.
     * @return number of KV pages spanned by {@code length}.
     */
    public int numPagesForLength(int length) {
        return (length + pageSize - 1) / pageSize;
    }

    /**
     * Decode steps remaining before the next KV page boundary (uniform cache length).
     *
     * @param cacheLen inclusive cached token count for the current step.
     * @return {@code 0} when the next decode step crosses into a new page bucket.
     */
    public int stepsUntilPageBoundary(int cacheLen) {
        int rem = cacheLen % pageSize;
        return rem == 0 ? 0 : pageSize - rem;
    }

    /**
     * First inclusive cache length in the page bucket after {@code numPages}.
     *
     * @param numPages current KV page count.
     * @return cache length for the first step in bucket {@code numPages + 1}.
     */
    public int firstCacheLenInNextPageBucket(int numPages) {
        return numPages * pageSize + 1;
    }

    /**
     * Uses live request page-table layout for attention and scratch slots for KV
     * writes so prefetch capture sees the same CSR tensors replay will use.
     *
     * @param cacheLen inclusive cached token count for the prefetch step.
     * @param cachePos write position within the cache length.
     * @param batch    decode batch size.
     */
    public void beginPrefetchDecodeGraphStep(int cacheLen, int cachePos, int batch) {
        ensureBound();
        prefetchSavedMeta = stepFlashInferMeta;
        prefetchSavedUniformLen = stepFlashInferUniformLen;
        prefetchSavedLengths = stepFlashInferLengths;
        stepFlashInferMeta = buildFlashInferMetadata(cacheLen);
        stepFlashInferUniformLen = cacheLen;
        stepFlashInferLengths = null;
        ensurePrefetchSlots(cacheLen);
        ensureDecodeKvIndexBuf(batch);
        long slot = prefetchSlots[cachePos];
        for (int b = 0; b < batch; b++) {
            decodeKvIndexBuf.put_(slot, b);
        }
    }

    /**
     * Returns the shared step FlashInfer metadata.
     *
     * @return shared step metadata (do not close).
     */
    public FlashInferKvMetadata currentStepFlashInferMetadata() {
        return stepFlashInferMeta;
    }

    /**
     * Installs CSR metadata captured during prefetch so graph replay reuses the
     * same tensor addresses as capture.
     *
     * @param meta       prefetched FlashInfer CSR metadata.
     * @param uniformLen uniform inclusive cache length for the step.
     */
    public void installPrefetchedStepMetadata(FlashInferKvMetadata meta, int uniformLen) {
        if (meta == null) {
            throw new IllegalArgumentException("meta must not be null");
        }
        if (stepFlashInferMeta != null && stepFlashInferMeta != meta) {
            clearStepFlashInferMetadata();
        }
        stepFlashInferMeta = meta;
        stepFlashInferUniformLen = uniformLen;
        stepFlashInferLengths = null;
    }

    /** Restores live step metadata after {@link #beginPrefetchDecodeGraphStep}. */
    public void endPrefetchDecodeGraphStep() {
        stepFlashInferMeta = prefetchSavedMeta;
        stepFlashInferUniformLen = prefetchSavedUniformLen;
        stepFlashInferLengths = prefetchSavedLengths;
        prefetchSavedMeta = null;
        prefetchSavedUniformLen = -1;
        prefetchSavedLengths = null;
    }

    /**
     * Updates FlashInfer metadata and the static KV index before graph replay.
     *
     * @param cacheLen inclusive cache length for the active request(s).
     * @param startPos KV write position for this decode step.
     */
    public void prepareDecodeGraphStep(int cacheLen, int startPos) {
        prepareDecodeGraphStep(cacheLen, new int[]{startPos});
    }

    /**
     * Updates FlashInfer metadata and per-row KV indices before graph replay.
     *
     * @param cacheLen       inclusive cache length (uniform across the batch).
     * @param cachePositions KV write position per batch row.
     */
    public void prepareDecodeGraphStep(int cacheLen, int[] cachePositions) {
        if (cachePositions == null || cachePositions.length == 0) {
            throw new IllegalArgumentException("cachePositions must be non-empty");
        }
        ensureBound();
        int batch = cachePositions.length;
        refreshDecodeGraphMetadata(cacheLen, batch);
        ensureDecodeKvIndexBuf(batch);
        for (int b = 0; b < batch; b++) {
            long slot = requestSlots[b][cachePositions[b]];
            decodeKvIndexBuf.put_(slot, b);
        }
    }

    /**
     * The fixed-address page table decode graphs read (see {@link #prepareDecodeGraphStep}).
     *
     * @param batch decode batch size.
     * @return the metadata; its tensors keep their addresses for the life of the pool.
     * @throws IllegalStateException if {@link #prepareDecodeGraphStep} has not run for this batch size.
     */
    public FlashInferKvMetadata decodeGraphMetadata(int batch) {
        FlashInferKvMetadata meta = decodeGraphMeta.get(batch);
        if (meta == null) {
            throw new IllegalStateException("decode graph metadata not prepared for batch " + batch);
        }
        return meta;
    }

    private void refreshDecodeGraphMetadata(int cacheLen, int batch) {
        if (requestSlots.length != batch) {
            throw new IllegalStateException("decode graph batch " + batch + " != bound batch " + requestSlots.length);
        }
        FlashInferKvMetadata meta = decodeGraphMeta.get(batch);
        if (meta == null) {
            // room for every page of the pool, so the buffers never have to grow (and move) later
            long capacityPages = Math.max(1, numSlots() / pageSize);
            var opts = new Tensor.Options().device(device).dtype(ScalarType.Int32);
            Tensor indptr = Tensor.zeros(opts, batch + 1);
            Tensor indices = Tensor.zeros(opts, batch * capacityPages);
            Tensor last = Tensor.zeros(opts, batch);
            indptr.detachFromScopes();
            indices.detachFromScopes();
            last.detachFromScopes();
            meta = new FlashInferKvMetadata(indptr, indices, last, pageSize);
            decodeGraphMeta.put(batch, meta);
        }
        int pages = (cacheLen + pageSize - 1) / pageSize;
        int rem = cacheLen % pageSize;
        int[] indptr = new int[batch + 1];
        int[] last = new int[batch];
        int[] flat = new int[batch * pages];
        int cursor = 0;
        for (int b = 0; b < batch; b++) {
            if (cacheLen > requestSlots[b].length) {
                throw new IllegalArgumentException("KV FlashInfer length out of range: " + cacheLen);
            }
            indptr[b] = cursor;
            last[b] = rem == 0 ? pageSize : rem;
            for (int p = 0; p < pages; p++) {
                flat[cursor++] = (int) (requestSlots[b][p * pageSize] / pageSize);
            }
        }
        indptr[batch] = cursor;
        copyIntsInto(meta.pagedKvIndptr(), indptr);
        copyIntsInto(meta.pagedKvLastPageLen(), last);
        copyIntsInto(meta.pagedKvIndices(), flat);
        // The FlashInfer decode plan splits the pages of each request among its work items. It is cached by the
        // address of the page table, which does not move here, so it must be dropped when the page count changes:
        // otherwise attention skips the pages added since it was made.
        if (batch != decodeGraphBatch || pages != decodeGraphPages) {
            decodeGraphBatch = batch;
            decodeGraphPages = pages;
            flashInferPlanEpoch++;
            if (flashInferWorkspace != null) {
                flashInferWorkspace.invalidateRuntimeCache();
            }
        }
    }

    private void ensureDecodeKvIndexBuf(int batch) {
        if (decodeKvIndexBuf != null && decodeKvIndexBuf.shape()[0] == batch) {
            return;
        }
        if (decodeKvIndexBuf != null) {
            decodeKvIndexBuf.close();
            decodeKvIndexBuf = null;
        }
        var opts = new Tensor.Options().device(device).dtype(ScalarType.Int64);
        decodeKvIndexBuf = Tensor.zeros(opts, batch);
        decodeKvIndexBuf.detachFromScopes();
    }

    /**
     * Updates FlashInfer metadata and the flat {@code [batch*windowLen]} KV
     * write-index buffer before a verify-graph replay (single-request form).
     *
     * @param cacheLen  inclusive cache length for the active request.
     * @param startPos  KV write position for the first token of the window.
     * @param windowLen number of tokens written by this verify step.
     */
    public void prepareVerifyGraphStep(int cacheLen, int startPos, int windowLen) {
        prepareVerifyGraphStep(cacheLen, new int[]{startPos}, windowLen);
    }

    /**
     * Updates FlashInfer metadata and the flat {@code [batch*windowLen]} KV
     * write-index buffer before a verify-graph replay.
     *
     * @param cacheLen       inclusive cache length (uniform across the batch).
     * @param startPositions KV write position of the window's first token per batch row.
     * @param windowLen      number of tokens written by this verify step (uniform across the batch).
     */
    public void prepareVerifyGraphStep(int cacheLen, int[] startPositions, int windowLen) {
        if (startPositions == null || startPositions.length == 0) {
            throw new IllegalArgumentException("startPositions must be non-empty");
        }
        if (windowLen < 1) {
            throw new IllegalArgumentException("windowLen must be >= 1");
        }
        int batch = startPositions.length;
        prepareVerifyGraphMetadata(cacheLen, batch);
        writeVerifyKvIndex(startPositions, windowLen);
    }

    private void writeVerifyKvIndex(int[] startPositions, int windowLen) {
        int batch = startPositions.length;
        ensureVerifyKvIndexBuf(batch, windowLen);
        long[] flat = new long[batch * windowLen];
        for (int b = 0; b < batch; b++) {
            long[] slots = requestSlots[b];
            int start = startPositions[b];
            for (int t = 0; t < windowLen; t++) {
                flat[b * windowLen + t] = slots[start + t];
            }
        }
        try (Tensor cpu = Tensor.of(flat)) {
            if (device.isCUDA()) {
                try (Tensor gpu = cpu.to(device)) {
                    smile.torch.Native.copy_(verifyKvIndexBuf, gpu);
                }
            } else {
                smile.torch.Native.copy_(verifyKvIndexBuf, cpu);
            }
        }
    }

    /**
     * Ragged form of {@link #prepareVerifyGraphStep(int, int[], int)}: rows (concurrent requests)
     * may be at different cache lengths. Rewrites the graph's fixed-address CSR and KV write index.
     *
     * @param cacheLengths   inclusive cache length per batch row.
     * @param startPositions KV write position of each row's first window token.
     * @param windowLen      tokens written per row.
     */
    public void prepareVerifyGraphStepRagged(int[] cacheLengths, int[] startPositions, int windowLen) {
        if (startPositions == null || startPositions.length == 0
                || cacheLengths == null || cacheLengths.length != startPositions.length) {
            throw new IllegalArgumentException("cacheLengths/startPositions must be non-empty and equal length");
        }
        int batch = startPositions.length;
        prepareVerifyGraphMetadata(cacheLengths, batch);
        writeVerifyKvIndex(startPositions, windowLen);
    }

    /**
     * Rewrites the verify CUDA graph's own CSR page table in place for a uniform
     * {@code cacheLen}. The tensors keep a fixed address for as long as the batch
     * size and the request capacity are unchanged, so a single captured graph
     * stays valid across every page-count change (the previous per-step CSR was
     * rebuilt at a new address whenever the page count grew, forcing a new
     * warmup + capture roughly every {@code pageSize} tokens).
     *
     * @param cacheLen inclusive cache length for every row.
     * @param batch    active batch size.
     */
    private void prepareVerifyGraphMetadata(int cacheLen, int batch) {
        int[] lens = new int[batch];
        Arrays.fill(lens, cacheLen);
        prepareVerifyGraphMetadata(lens, batch);
    }

    /**
     * Ragged form of {@link #prepareVerifyGraphMetadata(int, int)}: each row has its own inclusive
     * cache length, so the CSR indptr is non-uniform. The tensors still keep a fixed address while
     * the batch size and the largest request reservation are unchanged.
     */
    private void prepareVerifyGraphMetadata(int[] cacheLens, int batch) {
        ensureBound();
        if (requestSlots.length != batch) {
            throw new IllegalStateException("verify graph batch " + batch
                    + " != bound batch " + requestSlots.length);
        }
        int capacityPages = 0;
        int total = 0;
        for (int b = 0; b < batch; b++) {
            if (cacheLens[b] > requestSlots[b].length) {
                throw new IllegalArgumentException("KV FlashInfer length out of range: " + cacheLens[b]);
            }
            capacityPages = Math.max(capacityPages, (requestSlots[b].length + pageSize - 1) / pageSize);
            total += (cacheLens[b] + pageSize - 1) / pageSize;
        }
        if (verifyGraphMeta == null || verifyGraphMetaBatch != batch
                || verifyGraphMetaCapacityPages < capacityPages) {
            if (verifyGraphMeta != null) {
                verifyGraphMeta.close();
            }
            var opts = new Tensor.Options().device(device).dtype(ScalarType.Int32);
            Tensor indptr = Tensor.zeros(opts, batch + 1);
            Tensor indices = Tensor.zeros(opts, (long) batch * capacityPages);
            Tensor last = Tensor.zeros(opts, batch);
            indptr.detachFromScopes();
            indices.detachFromScopes();
            last.detachFromScopes();
            verifyGraphMeta = new FlashInferKvMetadata(indptr, indices, last, pageSize);
            verifyGraphMetaBatch = batch;
            verifyGraphMetaCapacityPages = capacityPages;
            verifyGraphMetaRealloc = true;
        }
        int[] indptrArr = new int[batch + 1];
        int[] lastArr = new int[batch];
        int[] flat = new int[total];
        int cursor = 0;
        for (int b = 0; b < batch; b++) {
            indptrArr[b] = cursor;
            int nPages = (cacheLens[b] + pageSize - 1) / pageSize;
            int rem = cacheLens[b] % pageSize;
            lastArr[b] = rem == 0 ? pageSize : rem;
            long[] slots = requestSlots[b];
            for (int p = 0; p < nPages; p++) {
                flat[cursor++] = (int) (slots[p * pageSize] / pageSize);
            }
        }
        indptrArr[batch] = cursor;
        copyIntsInto(verifyGraphMeta.pagedKvIndptr(), indptrArr);
        copyIntsInto(verifyGraphMeta.pagedKvLastPageLen(), lastArr);
        copyIntsInto(verifyGraphMeta.pagedKvIndices(), flat);
    }

    /** Copies {@code values} into the leading elements of an int32 device (or CPU) tensor. */
    private void copyIntsInto(Tensor dst, int[] values) {
        if (values.length == 0) {
            return;
        }
        try (Tensor cpu = Tensor.of(values);
             Tensor src = device.isCUDA() ? cpu.to(device) : cpu.copy();
             var span = Index.slice(0, values.length);
             Tensor view = dst.get(span)) {
            smile.torch.Native.copy_(view, src);
        }
    }

    /**
     * Returns the verify CUDA graph's fixed-address CSR (valid after
     * {@link #prepareVerifyGraphStep(int, int[], int)}); do not close.
     *
     * @return persistent verify-graph CSR metadata.
     */
    public FlashInferKvMetadata verifyGraphMetadata() {
        if (verifyGraphMeta == null) {
            throw new IllegalStateException("verify graph metadata not prepared");
        }
        return verifyGraphMeta;
    }

    /**
     * Returns and clears whether {@link #verifyGraphMetadata()} was reallocated (new
     * addresses) since the last call; a captured graph referencing the old
     * tensors must then be discarded.
     *
     * @return {@code true} when the persistent CSR tensors were replaced.
     */
    public boolean consumeVerifyGraphMetaRealloc() {
        boolean r = verifyGraphMetaRealloc;
        verifyGraphMetaRealloc = false;
        return r;
    }

    /**
     * Updates FlashInfer metadata and the flat {@code [batch*windowLen]} KV
     * write-index buffer before a batched eager verify forward whose rows
     * belong to different concurrent requests at different absolute cache
     * lengths — the multi-request counterpart of
     * {@link #prepareVerifyGraphStep(int, int[], int)}, which requires a
     * single {@code cacheLen} shared by every row (fine for the single-request
     * / graph-capturable cohort that method still serves).
     *
     * @param cacheLengths   inclusive cache length per batch row.
     * @param startPositions KV write position of the window's first token per batch row.
     * @param windowLen      number of tokens written by this verify step (uniform across the batch).
     */
    public void prepareVerifyGraphStep(int[] cacheLengths, int[] startPositions, int windowLen) {
        if (startPositions == null || startPositions.length == 0) {
            throw new IllegalArgumentException("startPositions must be non-empty");
        }
        if (cacheLengths == null || cacheLengths.length != startPositions.length) {
            throw new IllegalArgumentException("cacheLengths length must equal startPositions length");
        }
        if (windowLen < 1) {
            throw new IllegalArgumentException("windowLen must be >= 1");
        }
        sharedFlashInferMetadata(cacheLengths);
        int batch = startPositions.length;
        ensureVerifyKvIndexBuf(batch, windowLen);
        long[] flat = new long[batch * windowLen];
        for (int b = 0; b < batch; b++) {
            long[] slots = requestSlots[b];
            int start = startPositions[b];
            for (int t = 0; t < windowLen; t++) {
                flat[b * windowLen + t] = slots[start + t];
            }
        }
        try (Tensor cpu = Tensor.of(flat)) {
            if (device.isCUDA()) {
                try (Tensor gpu = cpu.to(device)) {
                    smile.torch.Native.copy_(verifyKvIndexBuf, gpu);
                }
            } else {
                smile.torch.Native.copy_(verifyKvIndexBuf, cpu);
            }
        }
    }

    private void ensureVerifyKvIndexBuf(int batch, int windowLen) {
        long needed = (long) batch * windowLen;
        if (verifyKvIndexBuf != null && verifyKvIndexBuf.shape()[0] == needed) {
            return;
        }
        if (verifyKvIndexBuf != null) {
            verifyKvIndexBuf.close();
            verifyKvIndexBuf = null;
        }
        var opts = new Tensor.Options().device(device).dtype(ScalarType.Int64);
        verifyKvIndexBuf = Tensor.zeros(opts, needed);
        verifyKvIndexBuf.detachFromScopes();
    }

    /**
     * Returns a stable query-side CSR {@code [batch+1]} tensor with values
     * {@code [0, windowLen, 2*windowLen, ...]}, rebuilt (new address) only
     * when the {@code (batch, windowLen)} bucket changes. Callers that need a
     * fixed address across a captured verify graph's lifetime must only call
     * this once per bucket, before capture, and reuse the returned tensor for
     * every replay in that bucket.
     *
     * @param batch     active batch size.
     * @param windowLen number of query tokens per row.
     * @return query-side CSR tensor; do not close (owned by the pool).
     */
    public Tensor verifyQoIndptrBuf(int batch, int windowLen) {
        long key = ((long) batch << 32) | (windowLen & 0xffffffffL);
        Tensor cached = verifyQoIndptrBufs.get(key);
        if (cached != null) {
            return cached;
        }
        int[] vals = new int[batch + 1];
        for (int b = 0; b <= batch; b++) {
            vals[b] = b * windowLen;
        }
        Tensor fresh;
        if (device.isCUDA()) {
            try (Tensor cpu = Tensor.of(vals)) {
                fresh = cpu.to(device);
            }
        } else {
            fresh = Tensor.of(vals);
        }
        fresh.detachFromScopes();
        verifyQoIndptrBufs.put(key, fresh);
        return fresh;
    }
    /**
     * Capacity reserved for the currently bound request, or {@code 0} if none.
     * Generation must not access positions {@code >=} this value.
     * @return bound request capacity in tokens.
     */
    public int requestCapacity() {
        return requestCapacity;
    }

    /**
     * Enables or disables SGLang-style prefix reuse via {@link #bindWithPrefix}.
     * When disabled, {@link #bindWithPrefix} behaves like contiguous
     * {@link #bindRequests}({@code 1}, {@code totalCapacity}).
     *
     * @param enabled {@code true} to match/insert against the radix tree.
     */
    public void setPrefixReuseEnabled(boolean enabled) {
        this.prefixReuseEnabled = enabled;
    }

    /**
     * Returns whether prefix reuse is enabled.
     * @return {@code true} if prefix reuse is enabled.
     */
    public boolean isPrefixReuseEnabled() {
        return prefixReuseEnabled;
    }

    /**
     * Cumulative prompt tokens seen by prefix bind (full length, not page-floored).
     * @return cumulative prompt token count.
     */
    public long prefixPromptTokens() {
        return prefixPromptTokens.get();
    }

    /**
     * Cumulative matched prefix tokens.
     * @return cumulative matched token count.
     */
    public long prefixMatchTokens() {
        return prefixMatchTokens.get();
    }

    /**
     * Cumulative tokens inserted into the radix tree.
     * @return cumulative inserted token count.
     */
    public long prefixInsertTokens() {
        return prefixInsertTokens.get();
    }

    /**
     * Reserves a page-aligned slot map for each item in a batch. Must be called
     * before {@link #put}/{@link #get} for a request. Previously bound slots
     * (including multi-request bindings) are released without radix insert.
     * Physical pages need not be contiguous (paged attention).
     *
     * <p>Capacity is page-aligned and <em>clamped</em> to free pages in the
     * static pool (after radix eviction). The pool never grows. Callers should
     * read {@link #requestCapacity()} and stop generation at that limit.
     *
     * @param batchSize number of parallel requests.
     * @param capacity  desired slots reserved per request (prompt + generation).
     * @throws IllegalStateException if no page can be reserved per request.
     */
    public void bindRequests(int batchSize, int capacity) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1");
        }
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be >= 1");
        }
        releaseAllBindings();
        int desired = pageAlignUp(capacity);
        tryEvictFor(batchSize * (long) desired);
        int maxPerRequest = (freeSlots() / batchSize / pageSize) * pageSize;
        int aligned = Math.min(desired, maxPerRequest);
        if (aligned < pageSize) {
            throw new IllegalStateException(String.format(
                    "KV cache exhausted: need at least %d slots per request for batch %d, have %d free",
                    pageSize, batchSize, freeSlots()));
        }
        if (aligned < desired) {
            logger.info("KV bind clamped: requested={}, bound={} (free slots before alloc={})",
                    desired, aligned, freeSlots());
        }
        requestSlots = new long[batchSize][];
        requestCapacity = aligned;
        matchedPrefixLen = 0;
        lockedNode = null;
        long[] allPrivate = new long[batchSize * aligned];
        int privateOffset = 0;
        for (int b = 0; b < batchSize; b++) {
            long[] slots = alloc(aligned);
            requestSlots[b] = slots;
            System.arraycopy(slots, 0, allPrivate, privateOffset, aligned);
            privateOffset += aligned;
        }
        privateSlots = allPrivate;
    }

    /**
     * Match a prompt against the radix tree, lock the matched node, allocate
     * suffix/decode slots, and bind a slot map for batch size 1.
     *
     * <p>Clears any multi-request bindings first so
     * {@link smile.llm.LanguageModel#generate} remains exclusive.
     *
     * <p>Desired {@code totalCapacity} is clamped to matched prefix plus free
     * private pages. The static pool never grows. If the prompt itself cannot
     * fit after clamping, this method throws.
     *
     * @param promptTokens  prompt token ids.
     * @param totalCapacity desired slots (prompt + generation headroom).
     * @return page-aligned matched prefix length (0 if miss or reuse disabled).
     * @throws IllegalArgumentException if the prompt cannot fit in free KV slots.
     */
    public int bindWithPrefix(int[] promptTokens, int totalCapacity) {
        if (promptTokens == null) {
            throw new IllegalArgumentException("promptTokens must not be null");
        }
        if (totalCapacity < 1) {
            throw new IllegalArgumentException("totalCapacity must be >= 1");
        }
        if (!prefixReuseEnabled) {
            bindRequests(1, totalCapacity);
            if (requestCapacity < promptTokens.length) {
                int bound = requestCapacity;
                releaseAllBindings();
                throw new IllegalArgumentException(String.format(
                        "Prompt length %d exceeds free KV capacity %d",
                        promptTokens.length, bound));
            }
            return 0;
        }

        releaseAllBindings();
        RequestBinding binding = allocatePrefixBinding(promptTokens, totalCapacity, false);
        requestSlots = new long[][]{binding.slots()};
        requestCapacity = binding.capacity();
        matchedPrefixLen = binding.matchedPrefixLen();
        privateSlots = binding.privateSlots();
        lockedNode = binding.lockedNode();
        return binding.matchedPrefixLen();
    }

    /**
     * Allocates slots for one request without clearing other multi-request
     * bindings. If the multi-request map was empty, activates this request.
     *
     * <p>When another request is already bound, requires the full
     * {@code totalCapacity} (page-aligned) and throws
     * {@link KvCacheExhaustedException} when free KV is insufficient so the
     * caller can leave the job queued until Instant Eviction frees pages.
     * When no other request is bound, clamps to available capacity (after
     * radix eviction) so a sole request whose desired capacity exceeds the
     * total pool size can still proceed instead of deadlocking admission; if
     * the prompt itself cannot fit in the pool, throws
     * {@link IllegalArgumentException}.
     *
     * @param promptTokens  prompt token ids.
     * @param totalCapacity desired slots (prompt + generation headroom).
     * @return request id ({@code > 0}).
     * @throws KvCacheExhaustedException if another request is bound and the
     *         pool cannot reserve {@code totalCapacity}.
     * @throws IllegalArgumentException if {@code promptTokens.length} exceeds
     *         the available KV capacity.
     */
    public int bindRequest(int[] promptTokens, int totalCapacity) {
        if (promptTokens == null) {
            throw new IllegalArgumentException("promptTokens must not be null");
        }
        if (totalCapacity < 1) {
            throw new IllegalArgumentException("totalCapacity must be >= 1");
        }

        boolean mapWasEmpty = bindings.isEmpty();
        // Exclusive legacy bind (LanguageModel.generate) yields to multi-request.
        if (mapWasEmpty && (requestSlots != null || privateSlots != null || lockedNode != null)) {
            releaseLegacyBinding();
        }

        boolean requireFull = !mapWasEmpty;
        RequestBinding binding;
        if (!prefixReuseEnabled) {
            binding = allocateContiguousBinding(totalCapacity, promptTokens.length, requireFull);
        } else {
            binding = allocatePrefixBinding(promptTokens, totalCapacity, requireFull);
        }

        int id = nextRequestId.getAndIncrement();
        bindings.put(id, binding);
        if (mapWasEmpty) {
            activateStep(id);
        }
        return id;
    }

    /**
     * Returns the bound capacity (in token slots) for a multi-request binding.
     *
     * @param requestId id returned by {@link #bindRequest}.
     * @return reserved capacity in tokens, or {@code 0} if unknown.
     */
    public int requestCapacity(int requestId) {
        RequestBinding binding = bindings.get(requestId);
        return binding == null ? 0 : binding.capacity();
    }

    /**
     * Returns whether {@code requestId} currently has a multi-request binding.
     *
     * @param requestId id returned by {@link #bindRequest}.
     * @return {@code true} when bound.
     */
    public boolean isBound(int requestId) {
        return bindings.containsKey(requestId);
    }

    /**
     * Page-aligned matched prefix length for a multi-request binding.
     *
     * @param requestId id returned by {@link #bindRequest}.
     * @return matched prefix length, or {@code 0} if unknown.
     */
    public int matchedPrefixLen(int requestId) {
        RequestBinding binding = bindings.get(requestId);
        return binding == null ? 0 : binding.matchedPrefixLen();
    }

    /**
     * Instant Eviction: free this request's private pages; unlock its radix node.
     *
     * @param requestId id returned by {@link #bindRequest}.
     */
    public void unbindRequest(int requestId) {
        RequestBinding binding = bindings.remove(requestId);
        if (binding == null) {
            return;
        }
        freeBindingResources(binding, true);
        clearActivationIfPresent(requestId);
        if (bindings.isEmpty()) {
            // Drop activateStep leftovers so emptyCache is not blocked.
            requestSlots = null;
            requestCapacity = 0;
            activeRequestIds = null;
        }
    }

    /**
     * Inserts the sequence into the radix tree (prefix reuse) then
     * {@link #unbindRequest}.
     *
     * @param requestId      id returned by {@link #bindRequest}.
     * @param sequenceTokens prompt and generated token ids (no pad).
     */
    public void finishRequest(int requestId, int[] sequenceTokens) {
        RequestBinding binding = bindings.get(requestId);
        if (binding == null) {
            return;
        }
        if (!prefixReuseEnabled || sequenceTokens == null) {
            unbindRequest(requestId);
            return;
        }
        insertAndFreePrivate(binding, sequenceTokens);
        bindings.remove(requestId);
        freeBindingResources(binding, false);
        clearActivationIfPresent(requestId);
        if (bindings.isEmpty()) {
            requestSlots = null;
            requestCapacity = 0;
            activeRequestIds = null;
        }
    }

    /**
     * Sets the active step batch used by {@link #put}/{@link #get}/
     * {@link #buildFlashInferMetadata}/{@link #ensureRequest} to the given
     * request ids (in order). Capacities may differ per request;
     * {@link #ensureRequest} verifies each {@code requestSlots[b].length >= endPos}.
     *
     * @param requestIds bound request ids from {@link #bindRequest}.
     */
    public void activateStep(int... requestIds) {
        if (requestIds == null || requestIds.length == 0) {
            throw new IllegalArgumentException("requestIds must be non-empty");
        }
        boolean sameCohort = activeRequestIds != null && Arrays.equals(activeRequestIds, requestIds);
        if (!sameCohort) {
            clearStepFlashInferMetadata();
        } else if (flashInferWorkspace != null) {
            flashInferWorkspace.invalidatePrefillRuntimeCache();
        }
        long[][] slots = new long[requestIds.length][];
        int minCap = Integer.MAX_VALUE;
        for (int i = 0; i < requestIds.length; i++) {
            RequestBinding binding = bindings.get(requestIds[i]);
            if (binding == null) {
                throw new IllegalArgumentException("Unknown request id: " + requestIds[i]);
            }
            slots[i] = binding.slots();
            minCap = Math.min(minCap, binding.capacity());
        }
        requestSlots = slots;
        requestCapacity = minCap;
        // Multi-request private/lock state stays in RequestBinding only.
        matchedPrefixLen = 0;
        privateSlots = null;
        lockedNode = null;
        activeRequestIds = Arrays.copyOf(requestIds, requestIds.length);
    }

    /**
     * Number of currently bound requests (multi-request map size, or legacy
     * exclusive batch size when the map is empty).
     *
     * @return bound request count.
     */
    public int boundRequestCount() {
        if (!bindings.isEmpty()) {
            return bindings.size();
        }
        // Legacy exclusive bind: only count when activateStep is live.
        // Stale requestSlots with null activeRequestIds must not block emptyCache.
        if (activeRequestIds != null && requestSlots != null) {
            return requestSlots.length;
        }
        return 0;
    }

    /**
     * Inserts prompt+completion into the radix tree, frees duplicate/private
     * pages not retained by the tree, and unlocks the matched node.
     *
     * <p>If exactly one multi-request binding exists, finishes that binding.
     * Otherwise finishes the sole active legacy binding (LanguageModel.generate).
     *
     * @param sequenceTokens prompt and generated token ids (no pad).
     */
    public void finishRequest(int[] sequenceTokens) {
        if (bindings.size() == 1) {
            finishRequest(bindings.keySet().iterator().next(), sequenceTokens);
            return;
        }
        if (requestSlots == null) {
            return;
        }
        if (!prefixReuseEnabled || sequenceTokens == null) {
            releaseAllBindings();
            return;
        }

        int aligned = (sequenceTokens.length / pageSize) * pageSize;
        if (aligned > 0 && requestSlots.length == 1) {
            if (aligned > requestCapacity) {
                aligned = (requestCapacity / pageSize) * pageSize;
            }
            int[] tokens = Arrays.copyOf(sequenceTokens, aligned);
            long[] slots = Arrays.copyOf(requestSlots[0], aligned);
            try (Tensor kvIndices = Tensor.of(slots)) {
                InsertResult inserted = radix.insert(tokens, kvIndices);
                int keepFrom = inserted.prefixLen();
                // Newly stored tokens are [keepFrom, aligned); retain those pages.
                // Free private pages outside that retained range.
                freePrivateOutside(matchedPrefixLen, privateSlots, keepFrom, aligned);
                privateSlots = null;
                prefixInsertTokens.addAndGet(Math.max(0, aligned - keepFrom));
            }
        } else {
            // Nothing page-aligned to insert; free all private pages.
            freePrivateOutside(matchedPrefixLen, privateSlots, Integer.MAX_VALUE, 0);
            privateSlots = null;
        }

        unlockMatched();
        requestSlots = null;
        requestCapacity = 0;
        matchedPrefixLen = 0;
    }

    /**
     * Releases slots reserved by {@link #bindRequests} / {@link #bindWithPrefix}
     * (and any multi-request bindings) without inserting into the radix tree.
     * Tree-owned matched pages are not freed.
     */
    public void unbindRequests() {
        releaseAllBindings();
    }

    /**
     * Ensures a request binding exists and is large enough for {@code endPos}.
     * Never grows the static pool: if capacity is insufficient, throws
     * {@link KvCacheExhaustedException}. Callers must bind up front and stop
     * generation at {@link #requestCapacity()}.
     *
     * <p>When capacities differ across the active step, each
     * {@code requestSlots[b].length} must be {@code >= endPos}.
     *
     * @param batchSize number of parallel requests.
     * @param endPos    exclusive end position that will be accessed.
     * @throws KvCacheExhaustedException if unbound or {@code endPos} exceeds capacity.
     */
    public void ensureRequest(int batchSize, int endPos) {
        if (requestSlots != null && requestSlots.length == batchSize) {
            boolean ok = true;
            for (long[] row : requestSlots) {
                if (row.length < endPos) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return;
            }
            int minLen = requestSlots[0].length;
            for (int b = 1; b < requestSlots.length; b++) {
                minLen = Math.min(minLen, requestSlots[b].length);
            }
            throw new KvCacheExhaustedException(String.format(
                    "KV cache exhausted: need endPos=%d, bound capacity=%d (pool does not grow)",
                    endPos, minLen));
        }
        if (requestSlots == null) {
            throw new KvCacheExhaustedException(
                    "No request bound; call bindRequests() or bindWithPrefix() first");
        }
        throw new KvCacheExhaustedException(String.format(
                "KV cache exhausted: need endPos=%d, bound capacity=%d (pool does not grow)",
                endPos, requestCapacity));
    }

    private void ensureRequestRow(int row, int endPos) {
        ensureBound();
        if (row < 0 || row >= requestSlots.length) {
            throw new IllegalArgumentException("KV row out of range: " + row);
        }
        if (endPos > requestSlots[row].length) {
            throw new KvCacheExhaustedException(String.format(
                    "KV cache exhausted: need endPos=%d, bound capacity=%d (pool does not grow)",
                    endPos, requestSlots[row].length));
        }
    }

    /**
     * Writes key/value activations for the bound batch at positions
     * {@code [startPos, startPos + seqlen)}.
     *
     * @param layer    layer index.
     * @param startPos starting position within each request's reserved range.
     * @param k        keys shaped {@code [batch, seqlen, numKvHeads, headDim]}.
     * @param v        values shaped {@code [batch, seqlen, numKvHeads, headDim]}.
     */
    public void put(int layer, int startPos, Tensor k, Tensor v) {
        long[] shape = k.shape();
        int batch = (int) shape[0];
        int seqlen = (int) shape[1];
        int[] starts = new int[batch];
        Arrays.fill(starts, startPos);
        put(layer, starts, k, v);
    }

    /**
     * Writes key/value activations at a per-row start position (typically
     * decode {@code seqlen == 1} with unequal positions across the batch).
     *
     * @param layer     layer index.
     * @param startPos  write start position per batch row ({@code length == batch}).
     * @param k         keys shaped {@code [batch, seqlen, numKvHeads, headDim]}.
     * @param v         values shaped {@code [batch, seqlen, numKvHeads, headDim]}.
     */
    public void put(int layer, int[] startPos, Tensor k, Tensor v) {
        put(layer, startPos, k, v, null);
    }

    /**
     * Like {@link #put(int, int[], Tensor, Tensor)} with the physical slot of every written position already
     * on the device ({@code [batch * seqlen]}, row-major), so a model can upload it once per step instead of once
     * per layer. Ignored when a decode/verify CUDA-graph index buffer is active.
     *
     * @param layer    layer index.
     * @param startPos write start position per batch row ({@code length == batch}).
     * @param k        keys shaped {@code [batch, seqlen, numKvHeads, headDim]}.
     * @param v        values shaped {@code [batch, seqlen, numKvHeads, headDim]}.
     * @param slotIdx  device tensor of slots, or {@code null} to build it from the host.
     */
    public void put(int layer, int[] startPos, Tensor k, Tensor v, Tensor slotIdx) {
        long[] shape = k.shape();
        int batch = (int) shape[0];
        int seqlen = (int) shape[1];
        if (startPos == null || startPos.length != batch) {
            throw new IllegalArgumentException("startPos length must equal batch size");
        }
        // With caller-supplied slots only the bound rows are checked: padded rows (CUDA-graph batches rounded up to
        // a power of two) repeat a bound row's slots.
        int checkedRows = slotIdx != null ? Math.min(batch, requestSlots.length) : batch;
        for (int b = 0; b < checkedRows; b++) {
            ensureRequestRow(b, startPos[b] + seqlen);
        }

        Tensor idx;
        boolean closeIdx = false;
        if (decodeGraphBuffers && seqlen == 1) {
            // Index updated in prepareDecodeGraphStep() before capture/replay; must not
            // scalar-put from CPU during CUDA graph capture.
            if (decodeKvIndexBuf == null || decodeKvIndexBuf.shape()[0] != batch) {
                throw new IllegalStateException("decode KV index buffer not prepared for batch " + batch);
            }
            idx = decodeKvIndexBuf;
        } else if (verifyGraphBuffers) {
            // Index updated in prepareVerifyGraphStep() before capture/replay; must not
            // scalar-put from CPU during CUDA graph capture. Structurally independent from
            // the decodeGraphBuffers branch above (different buffer, different shape).
            long needed = (long) batch * seqlen;
            if (verifyKvIndexBuf == null || verifyKvIndexBuf.shape()[0] != needed) {
                throw new IllegalStateException(
                        "verify KV index buffer not prepared for batch " + batch + ", seqlen " + seqlen);
            }
            idx = verifyKvIndexBuf;
        } else if (slotIdx != null) {
            idx = slotIdx;
        } else {
            long[] indices = new long[batch * seqlen];
            for (int b = 0; b < batch; b++) {
                long[] slots = requestSlots[b];
                int start = startPos[b];
                for (int t = 0; t < seqlen; t++) {
                    indices[b * seqlen + t] = slots[start + t];
                }
            }
            idx = Tensor.of(indices);
            closeIdx = true;
        }

        try (var layerIdx = Index.of(layer);
             var layerK = kCache.get(layerIdx);
             var layerV = vCache.get(layerIdx)) {
            Tensor kf = k.reshape(batch * (long) seqlen, numKvHeads, headDim);
            Tensor vf = v.reshape(batch * (long) seqlen, numKvHeads, headDim);
            // Marlin (and other) backends may emit a different activation dtype than
            // the pool (e.g. BF16 compute into FP16 KV). Cast before index_put.
            if (kf.dtype() != dtype) {
                Tensor cast = kf.to(dtype);
                if (cast != kf) {
                    kf.close();
                }
                kf = cast;
            }
            if (vf.dtype() != dtype) {
                Tensor cast = vf.to(dtype);
                if (cast != vf) {
                    vf.close();
                }
                vf = cast;
            }
            if (smile.llm.quant.Fp8KvCodec.isFp8(dtype)) {
                float ks = smile.llm.quant.Fp8KvCodec.computeScale(kf, smile.llm.quant.Fp8KvCodec.E4M3_MAX);
                float vs = smile.llm.quant.Fp8KvCodec.computeScale(vf, smile.llm.quant.Fp8KvCodec.E4M3_MAX);
                // Running max scale so older tokens stay in range.
                kScale = Math.max(kScale, ks);
                vScale = Math.max(vScale, vs);
                Tensor kq = smile.llm.quant.Fp8KvCodec.quantize(kf, kScale, dtype);
                Tensor vq = smile.llm.quant.Fp8KvCodec.quantize(vf, vScale, dtype);
                layerK.put_(kq, idx);
                layerV.put_(vq, idx);
                kq.close();
                vq.close();
            } else if (!smile.torch.Native.kvWrite(layerK, layerV, kf, vf, idx)) {
                layerK.put_(kf, idx);
                layerV.put_(vf, idx);
            }
            kf.close();
            vf.close();
        } finally {
            if (closeIdx) {
                idx.close();
            }
        }
    }

    /**
     * Returns the physical slot of every position {@code [0, length)} of the bound
     * batch, row-major {@code [batch * length]}. Side caches (e.g. MSA index keys) use
     * these slots so they share allocation, prefix reuse and eviction with K/V. Rows whose reserved capacity
     * is shorter than {@code length} (requests of different lengths decoded in one batch) repeat their last
     * slot for the extra positions; the caller must mask those positions.
     *
     * @param length number of positions per row.
     * @return slot ids.
     */
    public long[] slotIndices(int length) {
        ensureBound();
        int batch = requestSlots.length;
        long[] indices = new long[batch * length];
        for (int b = 0; b < batch; b++) {
            long[] slots = requestSlots[b];
            int n = Math.min(length, slots.length);
            System.arraycopy(slots, 0, indices, b * length, n);
            // Rows shorter than the batch's longest row: repeat their last slot. Callers mask those positions.
            for (int t = n; t < length; t++) {
                indices[b * length + t] = slots[slots.length - 1];
            }
        }
        return indices;
    }

    /**
     * Returns the physical slot of positions {@code [startPos[b], startPos[b] + seqlen)} for
     * each bound row, row-major {@code [batch * seqlen]}, matching the layout of
     * {@link #put(int, int[], Tensor, Tensor)}. Slots are reserved lazily by {@code put}, so call
     * this after the K/V write for the same window.
     *
     * @param startPos write start position per row.
     * @param seqlen   positions per row.
     * @return slot ids.
     */
    public long[] slotIndices(int[] startPos, int seqlen) {
        ensureBound();
        int batch = requestSlots.length;
        if (startPos == null || startPos.length != batch) {
            throw new IllegalArgumentException("startPos length must equal batch size");
        }
        long[] indices = new long[batch * seqlen];
        for (int b = 0; b < batch; b++) {
            System.arraycopy(requestSlots[b], startPos[b], indices, b * seqlen, seqlen);
        }
        return indices;
    }

    /**
     * Reads key/value activations for positions {@code [0, length)} of the
     * bound batch.
     *
     * @param layer  layer index.
     * @param length number of positions to read.
     * @return {@code (keys, values)} each shaped
     *         {@code [batch, length, numKvHeads, headDim]}.
     */
    public Tuple2<Tensor, Tensor> get(int layer, int length) {
        ensureBound();
        int batch = requestSlots.length;
        for (int b = 0; b < batch; b++) {
            if (length > requestSlots[b].length) {
                throw new IllegalArgumentException("KV read exceeds bound request capacity");
            }
        }
        long[] indices = new long[batch * length];
        for (int b = 0; b < batch; b++) {
            long[] slots = requestSlots[b];
            for (int t = 0; t < length; t++) {
                indices[b * length + t] = slots[t];
            }
        }

        try (var idx = Tensor.of(indices);
             var layerIdx = Index.of(layer);
             var layerK = kCache.get(layerIdx);
             var layerV = vCache.get(layerIdx)) {
            // index_select materializes new storage; reshape is a view of that
            // storage. The flat tensors stay on the caller's Tensor.push scope
            // (not closed here) so LibTorch refcounting keeps storage alive.
            Tensor keys = layerK.get(idx).reshape(batch, length, numKvHeads, headDim);
            Tensor values = layerV.get(idx).reshape(batch, length, numKvHeads, headDim);
            if (smile.llm.quant.Fp8KvCodec.isFp8(dtype)) {
                Tensor kd = smile.llm.quant.Fp8KvCodec.dequantize(keys, kScale, computeDtype);
                Tensor vd = smile.llm.quant.Fp8KvCodec.dequantize(values, vScale, computeDtype);
                keys.close();
                values.close();
                return new Tuple2<>(kd, vd);
            }
            if (keys.dtype() != computeDtype) {
                Tensor kd = keys.to(computeDtype);
                Tensor vd = values.to(computeDtype);
                if (kd != keys) {
                    keys.close();
                }
                if (vd != values) {
                    values.close();
                }
                return new Tuple2<>(kd, vd);
            }
            return new Tuple2<>(keys, values);
        }
    }

    /**
     * One layer of the key cache {@code [numSlots, numKvHeads, headDim]} in the pool dtype, as a view.
     *
     * @param layer layer index.
     * @return the view; the caller closes it.
     */
    public Tensor keyLayer(int layer) {
        try (var layerIdx = Index.of(layer)) {
            return kCache.get(layerIdx);
        }
    }

    /**
     * One layer of the value cache; see {@link #keyLayer(int)}.
     *
     * @param layer layer index.
     * @return the view; the caller closes it.
     */
    public Tensor valueLayer(int layer) {
        try (var layerIdx = Index.of(layer)) {
            return vCache.get(layerIdx);
        }
    }

    /**
     * Returns whether K/V are stored in the compute dtype (not quantized FP8), so kernels can read them.
     *
     * @return {@code true} when K/V are stored in the compute dtype (not quantized FP8), so kernels can read them.
     */
    public boolean kvIsComputeDtype() {
        return dtype == computeDtype && !smile.llm.quant.Fp8KvCodec.isFp8(dtype);
    }

    /**
     * Like {@link #get(int, int)} for a batch whose rows have different reserved capacities: positions past a
     * row's own capacity read that row's last slot instead of failing. The caller must mask such positions
     * (a decode step masks everything beyond each row's current position).
     *
     * @param layer  layer index.
     * @param length number of positions to read per row.
     * @return {@code (keys, values)} each shaped {@code [batch, length, numKvHeads, headDim]}.
     */
    public Tuple2<Tensor, Tensor> getPadded(int layer, int length) {
        long[] indices = slotIndices(length);
        try (var idx = Tensor.of(indices)) {
            return getPadded(layer, length, idx);
        }
    }

    /**
     * {@link #getPadded(int, int)} with the {@code [batch * length]} slot index already on the device.
     *
     * @param layer  layer index.
     * @param length number of positions to read per row.
     * @param idx    device tensor from {@link #slotIndices(int)}; not closed here.
     * @return {@code (keys, values)} each shaped {@code [batch, length, numKvHeads, headDim]}.
     */
    public Tuple2<Tensor, Tensor> getPadded(int layer, int length, Tensor idx) {
        int batch = (int) (idx.shape()[0] / Math.max(1, length));
        try (
             var layerIdx = Index.of(layer);
             var layerK = kCache.get(layerIdx);
             var layerV = vCache.get(layerIdx)) {
            Tensor keys = layerK.get(idx).reshape(batch, length, numKvHeads, headDim);
            Tensor values = layerV.get(idx).reshape(batch, length, numKvHeads, headDim);
            if (smile.llm.quant.Fp8KvCodec.isFp8(dtype)) {
                Tensor kd = smile.llm.quant.Fp8KvCodec.dequantize(keys, kScale, computeDtype);
                Tensor vd = smile.llm.quant.Fp8KvCodec.dequantize(values, vScale, computeDtype);
                keys.close();
                values.close();
                return new Tuple2<>(kd, vd);
            }
            if (keys.dtype() != computeDtype) {
                Tensor kd = keys.to(computeDtype);
                Tensor vd = values.to(computeDtype);
                if (kd != keys) {
                    keys.close();
                }
                if (vd != values) {
                    values.close();
                }
                return new Tuple2<>(kd, vd);
            }
            return new Tuple2<>(keys, values);
        }
    }

    /**
     * Builds FlashInfer CSR page-table metadata for positions {@code [0, length)}.
     *
     * <p>Assumes tokens pack densely into pages (vLLM-style): virtual page
     * {@code p} starts at request position {@code p * pageSize}, and the
     * physical page id is taken from {@code requestSlots[b][p * pageSize]}.
     *
     * @param length number of cached positions (inclusive of the current step).
     * @return CSR metadata; caller owns and must close.
     */
    /**
     * Returns how many times the cached FlashInfer decode plan was dropped. A CUDA graph
     * capture needs the eager warmup steps of its bucket to run after the last drop.
     *
     * @return the plan epoch.
     */
    public long flashInferPlanEpoch() {
        return flashInferPlanEpoch;
    }

    /**
     * Releases step-scoped FlashInfer metadata (if any). Called automatically
     * at the start of each {@link #activateStep}.
     */
    public void clearStepFlashInferMetadata() {
        flashInferPlanEpoch++;
        if (flashInferWorkspace != null) {
            flashInferWorkspace.invalidateRuntimeCache();
            // The verify plan is content-independent (split-KV disabled) and the graph reads its own
            // fixed-address CSR when the verify CUDA graph is on, so clearing it here would only
            // break the warmup -> capture handshake ("plan not warmed"). Without the graph the plan
            // may split on KV length and be matched by tensor address, which a rebuilt CSR can reuse.
            if (!smile.llm.engine.VerifyCudaGraph.enabled()) {
                flashInferWorkspace.invalidateVerifyRuntimeCache();
            }
        }
        if (stepFlashInferMeta != null) {
            stepFlashInferMeta.close();
            stepFlashInferMeta = null;
        }
        stepFlashInferUniformLen = -1;
        stepFlashInferLengths = null;
    }

    /**
     * Seals the readable KV length for the active step without freeing pages.
     * Rebuilds FlashInfer CSR for {@code sealedLen} so attention cannot see
     * positions {@code >= sealedLen} (required after speculative reject).
     *
     * @param sealedLen inclusive committed token count ({@code [0, sealedLen)}).
     * @return {@code true} when the existing CSR was bumped in place (same
     *         tensor addresses survive); {@code false} when it was rebuilt
     *         (a genuine page-boundary crossing, or a ragged step) — callers
     *         holding a captured CUDA graph keyed to the old CSR addresses
     *         must invalidate it when this returns {@code false}.
     */
    public boolean sealLength(int sealedLen) {
        ensureBound();
        if (sealedLen < 0) {
            throw new IllegalArgumentException("sealedLen must be >= 0");
        }
        for (int b = 0; b < requestSlots.length; b++) {
            if (sealedLen > requestSlots[b].length) {
                throw new IllegalArgumentException(String.format(
                        "sealedLen %d exceeds bound capacity %d",
                        sealedLen, requestSlots[b].length));
            }
        }
        // Try the in-place bump first so a captured verify/decode graph's CSR
        // tensor addresses survive the round-to-round grow(+n)/shrink(reject)/
        // grow(+n) oscillation, as long as the window stays within the same KV
        // page count. Only a genuine page-boundary-crossing seal (or a ragged
        // step) falls through to the unconditional rebuild.
        if (sealedLen > 0 && stepFlashInferMeta != null && stepFlashInferLengths == null
                && requestSlots != null
                && bumpUniformFlashInferMetadata(sealedLen, requestSlots.length)) {
            return true;
        }
        clearStepFlashInferMetadata();
        if (sealedLen > 0) {
            stepFlashInferMeta = buildFlashInferMetadata(sealedLen);
            stepFlashInferUniformLen = sealedLen;
        }
        return false;
    }

    /**
     * Zeros K/V for positions {@code [fromPos, endPos)} on every layer of the
     * active batch (defense-in-depth for rejected speculative tails that share
     * a KV page with committed tokens).
     *
     * @param fromPos inclusive start position.
     * @param endPos  exclusive end position.
     */
    public void invalidateRange(int fromPos, int endPos) {
        ensureBound();
        if (fromPos < 0 || endPos < fromPos) {
            throw new IllegalArgumentException(
                    "invalidateRange requires 0 <= fromPos <= endPos");
        }
        if (fromPos == endPos) {
            return;
        }
        int batch = requestSlots.length;
        for (int b = 0; b < batch; b++) {
            if (endPos > requestSlots[b].length) {
                throw new IllegalArgumentException(String.format(
                        "invalidate endPos %d exceeds bound capacity %d",
                        endPos, requestSlots[b].length));
            }
        }
        int seqlen = endPos - fromPos;
        boolean prevGraph = decodeGraphBuffers;
        decodeGraphBuffers = false;
        try {
            var opts = new Tensor.Options()
                    .device(device).dtype(dtype).requireGradients(false);
            try (Tensor zeros = Tensor.zeros(opts, batch, seqlen, numKvHeads, headDim)) {
                for (int layer = 0; layer < numLayers; layer++) {
                    put(layer, fromPos, zeros, zeros);
                }
            }
        } finally {
            decodeGraphBuffers = prevGraph;
        }
    }

    /**
     * Whether a rejected speculative tail is explicitly zeroed in every layer. Off by default:
     * attention (FlashInfer and the torch-native path alike) only ever reads positions below the
     * sealed length, and the next window overwrites the tail before the length grows past it, so
     * the zeroing was pure defence-in-depth costing a handful of index-put kernels per layer per
     * row per round. {@code SMILE_MTP_ZERO_REJECTED_KV=1} restores it.
     */
    static final boolean ZERO_REJECTED_KV = "1".equals(System.getenv("SMILE_MTP_ZERO_REJECTED_KV"));

    /**
     * Whether rejected speculative tails are zeroed (see {@link #ZERO_REJECTED_KV}).
     *
     * @return {@code true} when zeroing is enabled.
     */
    public static boolean zeroRejectedKv() {
        return ZERO_REJECTED_KV;
    }

    /**
     * After a speculative window write of length {@code writtenEnd}, seal
     * attention to {@code sealedLen} and zero the rejected tail
     * {@code [sealedLen, writtenEnd)}. Does not free pages or shrink capacity.
     *
     * @param sealedLen  committed inclusive length after accept/reject.
     * @param writtenEnd exclusive end of the speculative window write.
     * @return {@code true} when the existing CSR was bumped in place (see
     *         {@link #sealLength}); {@code false} when it was rebuilt.
     */
    public boolean truncateTo(int sealedLen, int writtenEnd) {
        if (writtenEnd < sealedLen) {
            throw new IllegalArgumentException(
                    "writtenEnd must be >= sealedLen");
        }
        if (ZERO_REJECTED_KV && writtenEnd > sealedLen) {
            invalidateRange(sealedLen, writtenEnd);
        }
        return sealLength(sealedLen);
    }

    /**
     * Returns shared FlashInfer metadata for a uniform cache length within the
     * current step. Do not close the returned value.
     *
     * @param length number of cached positions (inclusive of the current step).
     * @return CSR metadata reused for all attention layers in this step.
     */
    public FlashInferKvMetadata sharedFlashInferMetadata(int length) {
        // The cached CSR is keyed by length AND batch size. Length alone is not enough: after a
        // single-request round the cache still holds a batch-1 table, and a batched round whose
        // rows share that length (the legacy MTP draft pool always sees lengths 1,2,3,... on
        // every row) would be handed it -- FlashInfer's planner then reads past the table and
        // divides by zero (SIGFPE) or faults.
        if (stepFlashInferMeta != null && stepFlashInferLengths == null
                && stepFlashInferUniformLen == length
                && (requestSlots == null
                    || stepFlashInferMeta.pagedKvLastPageLen().shape()[0] == requestSlots.length)) {
            return stepFlashInferMeta;
        }
        if (stepFlashInferMeta != null && stepFlashInferLengths == null
                && requestSlots != null
                && bumpUniformFlashInferMetadata(length, requestSlots.length)) {
            return stepFlashInferMeta;
        }
        clearStepFlashInferMetadata();
        stepFlashInferMeta = buildFlashInferMetadata(length);
        stepFlashInferUniformLen = length;
        return stepFlashInferMeta;
    }

    /**
     * Updates uniform CSR metadata in place when the cache length moves
     * (grows <em>or</em> shrinks) without changing KV page count (avoids
     * realloc + H2D). {@code pagedKvIndices} only depends on page ids, which
     * are unchanged whenever page count is unchanged, so this covers the
     * grow(+n)/shrink(reject)/grow(+n) oscillation of speculative rounds, not
     * just steady +1 decode growth.
     *
     * @param newLength new inclusive cache length.
     * @param batch     active batch size.
     * @return {@code true} when metadata was bumped in place.
     */
    private boolean bumpUniformFlashInferMetadata(int newLength, int batch) {
        int oldLen = stepFlashInferUniformLen;
        // Diagnostic probe (reinstating "+1 only") ruled this generalization OUT as
        // the cause of a reproducible ncclAllReduce/illegal-address crash under
        // SMILE_VERIFY_CUDA_GRAPH=1 + SMILE_DECODE_CUDA_GRAPH=1 — the crash
        // reproduced identically with the probe in place. See the verify-CUDA-graph
        // plan's debugging notes for the investigation; leading hypothesis has moved
        // to the native verify-capturable kernel's plan-cache scratch buffers.
        if (newLength < 1 || oldLen < 0 || stepFlashInferMeta == null) {
            return false;
        }
        if (requestSlots == null || requestSlots.length != batch) {
            return false;
        }
        int oldPages = numPagesForLength(oldLen);
        int newPages = numPagesForLength(newLength);
        if (newPages != oldPages) {
            return false;
        }
        int rem = newLength % pageSize;
        int newLast = rem == 0 ? pageSize : rem;
        stepFlashInferMeta.pagedKvLastPageLen().fill_(newLast);
        stepFlashInferUniformLen = newLength;
        return true;
    }

    /**
     * Updates ragged CSR {@code last_page_len} in place when every row grows by
     * one token within the same KV page (no new page indices).
     */
    private boolean bumpRaggedFlashInferMetadata(int[] newLengths) {
        if (stepFlashInferMeta == null || stepFlashInferLengths == null
                || stepFlashInferLengths.length != newLengths.length) {
            return false;
        }
        int batch = newLengths.length;
        int[] lastVals = new int[batch];
        for (int b = 0; b < batch; b++) {
            int oldLen = stepFlashInferLengths[b];
            int newLen = newLengths[b];
            if (newLen != oldLen + 1) {
                return false;
            }
            int oldPages = (oldLen + pageSize - 1) / pageSize;
            int newPages = (newLen + pageSize - 1) / pageSize;
            if (newPages != oldPages) {
                return false;
            }
            int rem = newLen % pageSize;
            lastVals[b] = rem == 0 ? pageSize : rem;
        }
        Tensor last = stepFlashInferMeta.pagedKvLastPageLen();
        try (Tensor cpu = Tensor.of(lastVals)) {
            if (device.isCUDA()) {
                try (Tensor gpu = cpu.to(device)) {
                    smile.torch.Native.copy_(last, gpu);
                }
            } else {
                smile.torch.Native.copy_(last, cpu);
            }
        }
        stepFlashInferLengths = newLengths.clone();
        return true;
    }

    /**
     * Returns shared FlashInfer metadata for ragged per-row cache lengths within
     * the current step. Do not close the returned value.
     *
     * @param lengths cached length per active request.
     * @return CSR metadata reused for all attention layers in this step.
     */
    public FlashInferKvMetadata sharedFlashInferMetadata(int[] lengths) {
        if (lengths == null || lengths.length == 0) {
            throw new IllegalArgumentException("lengths must be non-empty");
        }
        boolean uniform = true;
        for (int b = 1; b < lengths.length; b++) {
            if (lengths[b] != lengths[0]) {
                uniform = false;
                break;
            }
        }
        if (uniform) {
            return sharedFlashInferMetadata(lengths[0]);
        }
        if (stepFlashInferMeta != null && stepFlashInferLengths != null
                && Arrays.equals(stepFlashInferLengths, lengths)) {
            return stepFlashInferMeta;
        }
        if (bumpRaggedFlashInferMetadata(lengths)) {
            return stepFlashInferMeta;
        }
        clearStepFlashInferMetadata();
        stepFlashInferMeta = buildFlashInferMetadata(lengths);
        stepFlashInferLengths = lengths.clone();
        return stepFlashInferMeta;
    }

    /**
     * Builds FlashInfer CSR metadata for a uniform cache length.
     *
     * @param length inclusive cached token count.
     * @return FlashInfer KV metadata for the bound batch.
     */
    public FlashInferKvMetadata buildFlashInferMetadata(int length) {
        ensureBound();
        if (length < 0) {
            throw new IllegalArgumentException("KV FlashInfer length out of range: " + length);
        }
        int batch = requestSlots.length;
        for (int b = 0; b < batch; b++) {
            if (length > requestSlots[b].length) {
                throw new IllegalArgumentException("KV FlashInfer length out of range: " + length);
            }
        }
        if (length == 0) {
            Tensor indptr = Tensor.of(new int[batch + 1]);
            Tensor indices = Tensor.of(new int[0]);
            Tensor last = Tensor.of(new int[batch]);
            indptr.detachFromScopes();
            indices.detachFromScopes();
            last.detachFromScopes();
            return new FlashInferKvMetadata(indptr, indices, last, pageSize);
        }

        int[] indptrArr = new int[batch + 1];
        int totalPages = 0;
        int[] lastPageLen = new int[batch];
        int[] pagesPerBatch = new int[batch];
        for (int b = 0; b < batch; b++) {
            int nPages = (length + pageSize - 1) / pageSize;
            pagesPerBatch[b] = nPages;
            int rem = length % pageSize;
            lastPageLen[b] = (rem == 0) ? pageSize : rem;
            indptrArr[b] = totalPages;
            totalPages += nPages;
        }
        indptrArr[batch] = totalPages;

        int[] flatIndices = new int[totalPages];
        int cursor = 0;
        for (int b = 0; b < batch; b++) {
            long[] slots = requestSlots[b];
            int nPages = pagesPerBatch[b];
            for (int p = 0; p < nPages; p++) {
                int pos = p * pageSize;
                flatIndices[cursor++] = (int) (slots[pos] / pageSize);
            }
        }

        Tensor indptrT;
        Tensor indicesT;
        Tensor lastT;
        if (device.isCUDA()) {
            try (Tensor iCpu = Tensor.of(indptrArr);
                 Tensor nCpu = Tensor.of(flatIndices);
                 Tensor lCpu = Tensor.of(lastPageLen)) {
                indptrT = iCpu.to(device);
                indicesT = nCpu.to(device);
                lastT = lCpu.to(device);
            }
        } else {
            indptrT = Tensor.of(indptrArr);
            indicesT = Tensor.of(flatIndices);
            lastT = Tensor.of(lastPageLen);
        }
        indptrT.detachFromScopes();
        indicesT.detachFromScopes();
        lastT.detachFromScopes();
        return new FlashInferKvMetadata(indptrT, indicesT, lastT, pageSize);
    }

    /**
     * Builds FlashInfer CSR page-table metadata with a per-row cached length
     * (ragged decode batches).
     *
     * @param lengths cached length per active request ({@code length[b] == cacheLen}).
     * @return CSR metadata; caller owns and must close.
     */
    public FlashInferKvMetadata buildFlashInferMetadata(int[] lengths) {
        ensureBound();
        if (lengths == null || lengths.length != requestSlots.length) {
            throw new IllegalArgumentException("lengths length must equal active batch size");
        }
        int batch = requestSlots.length;
        for (int b = 0; b < batch; b++) {
            if (lengths[b] < 0) {
                throw new IllegalArgumentException("KV FlashInfer length out of range: " + lengths[b]);
            }
            if (lengths[b] > requestSlots[b].length) {
                throw new IllegalArgumentException("KV FlashInfer length out of range: " + lengths[b]);
            }
        }
        boolean uniform = true;
        for (int b = 1; b < batch; b++) {
            if (lengths[b] != lengths[0]) {
                uniform = false;
                break;
            }
        }
        if (uniform) {
            return buildFlashInferMetadata(lengths[0]);
        }

        int[] indptrArr = new int[batch + 1];
        int totalPages = 0;
        int[] lastPageLen = new int[batch];
        int[] pagesPerBatch = new int[batch];
        for (int b = 0; b < batch; b++) {
            int length = lengths[b];
            if (length == 0) {
                pagesPerBatch[b] = 0;
                lastPageLen[b] = 0;
            } else {
                int nPages = (length + pageSize - 1) / pageSize;
                pagesPerBatch[b] = nPages;
                int rem = length % pageSize;
                lastPageLen[b] = (rem == 0) ? pageSize : rem;
            }
            indptrArr[b] = totalPages;
            totalPages += pagesPerBatch[b];
        }
        indptrArr[batch] = totalPages;

        int[] flatIndices = new int[totalPages];
        int cursor = 0;
        for (int b = 0; b < batch; b++) {
            long[] slots = requestSlots[b];
            int nPages = pagesPerBatch[b];
            for (int p = 0; p < nPages; p++) {
                int pos = p * pageSize;
                flatIndices[cursor++] = (int) (slots[pos] / pageSize);
            }
        }

        Tensor indptrT;
        Tensor indicesT;
        Tensor lastT;
        if (device.isCUDA()) {
            try (Tensor iCpu = Tensor.of(indptrArr);
                 Tensor nCpu = Tensor.of(flatIndices);
                 Tensor lCpu = Tensor.of(lastPageLen)) {
                indptrT = iCpu.to(device);
                indicesT = nCpu.to(device);
                lastT = lCpu.to(device);
            }
        } else {
            indptrT = Tensor.of(indptrArr);
            indicesT = Tensor.of(flatIndices);
            lastT = Tensor.of(lastPageLen);
        }
        indptrT.detachFromScopes();
        indicesT.detachFromScopes();
        lastT.detachFromScopes();
        return new FlashInferKvMetadata(indptrT, indicesT, lastT, pageSize);
    }

    /**
     * Returns the key cache buffer {@code [numLayers, numSlots, numKvHeads, headDim]}.
     * @return key cache.
     */
    public Tensor keyCache() {
        return kCache;
    }

    /**
     * Returns the value cache buffer {@code [numLayers, numSlots, numKvHeads, headDim]}.
     * @return value cache.
     */
    public Tensor valueCache() {
        return vCache;
    }

    /**
     * Returns the number of KV heads stored in the pool.
     *
     * @return number of KV heads stored in the pool.
     */
    public int numKvHeads() {
        return numKvHeads;
    }

    /**
     * Returns the head dimension.
     *
     * @return head dimension.
     */
    public int headDim() {
        return headDim;
    }

    /**
     * Returns the hosting device.
     *
     * @return hosting device.
     */
    public Device device() {
        return device;
    }

    /**
     * Returns (and lazily creates) the FlashInfer workspace for this pool.
     * @return workspace, or {@code null} when FlashInfer is unavailable.
     */
    public synchronized smile.llm.attention.FlashInferWorkspace flashInferWorkspace() {
        if (flashInferWorkspace == null
                && smile.llm.attention.AttentionBackends.current()
                    == smile.llm.attention.AttentionBackend.FLASHINFER) {
            flashInferWorkspace = smile.llm.attention.FlashInferWorkspace.create(
                    device.isCUDA() ? Byte.toUnsignedInt(device.index()) : 0, 0L);
        }
        return flashInferWorkspace;
    }

    /**
     * Allocates {@code numTokens} slots (page-aligned) and returns their indices.
     * Used by the inference engine when inserting into the radix tree.
     *
     * <p>Pages are packed from the free list and need not be physically contiguous.
     * Within each page, slot indices remain {@code pageId * pageSize + offset}
     * so FlashInfer / gather paths can treat the result as a standard page table.
     *
     * @param numTokens number of tokens to allocate.
     * @return slot indices of length {@code alignedLen}.
     */
    public long[] alloc(int numTokens) {
        int pagesNeeded = (numTokens + pageSize - 1) / pageSize;
        int aligned = pagesNeeded * pageSize;
        ensureFreePages(pagesNeeded);
        long[] slots = new long[aligned];
        for (int p = 0; p < pagesNeeded; p++) {
            int page = freePages.removeFirst();
            long base = (long) page * pageSize;
            int offset = p * pageSize;
            for (int i = 0; i < pageSize; i++) {
                slots[offset + i] = base + i;
            }
        }
        return slots;
    }

    /**
     * Returns pages covering the given slot indices to the free list.
     * Slot indices should be page-aligned groups.
     *
     * @param slots slot indices to free.
     */
    public void free(long[] slots) {
        if (slots.length == 0) return;
        if (slots.length % pageSize != 0) {
            throw new IllegalArgumentException("free() requires page-aligned slot count");
        }
        for (int i = 0; i < slots.length; i += pageSize) {
            int page = (int) (slots[i] / pageSize);
            freePages.addLast(page);
        }
    }

    @Override
    public void close() {
        releaseAllBindings();
        for (Tensor t : verifyQoIndptrBufs.values()) {
            t.close();
        }
        verifyQoIndptrBufs.clear();
        if (verifyGraphMeta != null) {
            verifyGraphMeta.close();
            verifyGraphMeta = null;
        }
        radix.reset();
        if (flashInferWorkspace != null) {
            flashInferWorkspace.close();
            flashInferWorkspace = null;
        }
        kCache.close();
        vCache.close();
        if (prefetchSlots != null) {
            free(prefetchSlots);
            prefetchSlots = null;
        }
        freePages.clear();
    }

    // ===== Internal helpers =====

    private void ensureBound() {
        if (requestSlots == null) {
            throw new IllegalStateException("No request bound; call bindRequests() or bindWithPrefix() first");
        }
    }

    /**
     * Full-capacity bind for one multi-request entry (like {@link #bindRequests}(1, …)
     * without releasing other bindings). Physical pages may be non-contiguous.
     *
     * @param requireFull when {@code true}, fail instead of clamping below
     *                    {@code totalCapacity} (continuous-batching admission).
     */
    private RequestBinding allocateContiguousBinding(int totalCapacity, int promptLen,
                                                     boolean requireFull) {
        int desired = pageAlignUp(totalCapacity);
        tryEvictFor(desired);
        int maxPerRequest = (freeSlots() / pageSize) * pageSize;
        int aligned = Math.min(desired, maxPerRequest);
        if (aligned < pageSize) {
            throw new KvCacheExhaustedException(String.format(
                    "KV cache exhausted: need at least %d slots, have %d free",
                    pageSize, freeSlots()));
        }
        if (aligned < desired) {
            if (requireFull) {
                throw new KvCacheExhaustedException(String.format(
                        "KV cache exhausted: need %d slots, have %d free",
                        desired, freeSlots()));
            }
            logger.info("KV bind clamped: requested={}, bound={} (free slots before alloc={})",
                    desired, aligned, freeSlots());
        }
        if (aligned < promptLen) {
            throw new IllegalArgumentException(String.format(
                    "Prompt length %d exceeds free KV capacity %d", promptLen, aligned));
        }
        long[] slots = alloc(aligned);
        return new RequestBinding(slots, aligned, 0, slots, null);
    }

    /**
     * Prefix-match bind for one request without releasing other bindings.
     * Also used by exclusive {@link #bindWithPrefix} after {@link #releaseAllBindings}.
     *
     * @param requireFull when {@code true}, fail instead of clamping below
     *                    {@code totalCapacity} (continuous-batching admission).
     */
    private RequestBinding allocatePrefixBinding(int[] promptTokens, int totalCapacity,
                                                 boolean requireFull) {
        int desired = pageAlignUp(totalCapacity);

        long[] matchedSlots;
        RadixTreeNode matchNode;
        try (MatchResult match = radix.matchPrefix(promptTokens)) {
            // Empty int64 tensors have no data_ptr; avoid longArray() on miss.
            matchedSlots = match.length() == 0 ? new long[0] : match.indices().longArray();
            matchNode = match.lastNode();
        }
        int prefixLen = matchedSlots.length;
        if (prefixLen > desired) {
            throw new IllegalStateException("matched prefix longer than totalCapacity");
        }

        RadixTreeNode locked = null;
        if (matchNode != null && matchNode != radix.root) {
            radix.incLockRef(matchNode);
            locked = matchNode;
        }

        int suffixDesired = desired - prefixLen;
        tryEvictFor(suffixDesired);
        int suffixAvail = freeSlots();
        int alignedCapacity = prefixLen + Math.min(suffixDesired, suffixAvail);
        if (alignedCapacity < desired) {
            if (requireFull) {
                if (locked != null) {
                    radix.decLockRef(locked);
                }
                throw new KvCacheExhaustedException(String.format(
                        "KV cache exhausted: need %d slots (prefix=%d), have %d free suffix",
                        desired, prefixLen, suffixAvail));
            }
            logger.info("KV bind clamped: requested={}, bound={} (prefix={}, free suffix slots={})",
                    desired, alignedCapacity, prefixLen, suffixAvail);
        }

        int promptLen = promptTokens.length;
        if (alignedCapacity < promptLen) {
            if (locked != null) {
                radix.decLockRef(locked);
            }
            throw new IllegalArgumentException(String.format(
                    "Prompt length %d exceeds free KV capacity %d (prefix=%d)",
                    promptLen, alignedCapacity, prefixLen));
        }

        int suffixLen = alignedCapacity - prefixLen;
        long[] suffix = suffixLen > 0 ? alloc(suffixLen) : new long[0];

        long[] map = new long[alignedCapacity];
        if (prefixLen > 0) {
            System.arraycopy(matchedSlots, 0, map, 0, prefixLen);
        }
        if (suffixLen > 0) {
            System.arraycopy(suffix, 0, map, prefixLen, suffixLen);
        }

        // SGLang-style split: cached = matched prefix, new = still-to-prefill.
        int newTokens = Math.max(0, promptLen - prefixLen);
        prefixPromptTokens.addAndGet(promptLen);
        prefixMatchTokens.addAndGet(prefixLen);
        double hitRate = promptLen > 0 ? 100.0 * prefixLen / promptLen : 0.0;
        long cumMatch = prefixMatchTokens.get();
        long cumPrompt = prefixPromptTokens.get();
        long cumNew = cumPrompt - cumMatch;
        double cumHit = cumPrompt > 0 ? 100.0 * cumMatch / cumPrompt : 0.0;
        logger.debug(
                "KV prefix hit: #cached-token: {}, #new-token: {}, hitRate={} | cumulative #cached-token: {}, #new-token: {}, hitRate={}",
                prefixLen, newTokens, String.format("%.1f%%", hitRate),
                cumMatch, cumNew, String.format("%.1f%%", cumHit));

        return new RequestBinding(map, alignedCapacity, prefixLen, suffix, locked);
    }

    private void insertAndFreePrivate(RequestBinding binding, int[] sequenceTokens) {
        int aligned = (sequenceTokens.length / pageSize) * pageSize;
        if (aligned > 0) {
            if (aligned > binding.capacity()) {
                aligned = (binding.capacity() / pageSize) * pageSize;
            }
            int[] tokens = Arrays.copyOf(sequenceTokens, aligned);
            long[] slots = Arrays.copyOf(binding.slots(), aligned);
            try (Tensor kvIndices = Tensor.of(slots)) {
                InsertResult inserted = radix.insert(tokens, kvIndices);
                int keepFrom = inserted.prefixLen();
                freePrivateOutside(binding.matchedPrefixLen(), binding.privateSlots(),
                        keepFrom, aligned);
                prefixInsertTokens.addAndGet(Math.max(0, aligned - keepFrom));
            }
        } else {
            freePrivateOutside(binding.matchedPrefixLen(), binding.privateSlots(),
                    Integer.MAX_VALUE, 0);
        }
    }

    /**
     * Frees private pages and/or unlocks a multi-request binding.
     *
     * @param freePrivate {@code true} to return private slots to the free list
     *                    (Instant Eviction); {@code false} after radix insert
     *                    already freed unretained private pages.
     */
    private void freeBindingResources(RequestBinding binding, boolean freePrivate) {
        if (freePrivate && binding.privateSlots() != null && binding.privateSlots().length > 0) {
            free(binding.privateSlots());
        }
        if (binding.lockedNode() != null) {
            radix.decLockRef(binding.lockedNode());
        }
    }

    private void clearActivationIfPresent(int requestId) {
        if (activeRequestIds == null) {
            return;
        }
        for (int id : activeRequestIds) {
            if (id == requestId) {
                requestSlots = null;
                requestCapacity = 0;
                activeRequestIds = null;
                return;
            }
        }
    }

    /** Clears multi-request map and exclusive legacy binding. */
    private void releaseAllBindings() {
        // Any cached per-step CSR describes the bindings being released.
        clearStepFlashInferMetadata();
        for (RequestBinding binding : bindings.values()) {
            freeBindingResources(binding, true);
        }
        bindings.clear();
        activeRequestIds = null;
        releaseLegacyBinding();
    }

    /**
     * Drops the exclusive legacy binding: frees all {@link #privateSlots} and
     * unlocks without radix insert. Tree-owned matched slots are never freed.
     */
    private void releaseLegacyBinding() {
        if (requestSlots == null && privateSlots == null && lockedNode == null) {
            return;
        }
        if (privateSlots != null && privateSlots.length > 0) {
            free(privateSlots);
        }
        unlockMatched();
        requestSlots = null;
        requestCapacity = 0;
        matchedPrefixLen = 0;
        privateSlots = null;
    }

    private void unlockMatched() {
        if (lockedNode != null) {
            radix.decLockRef(lockedNode);
            lockedNode = null;
        }
    }

    private void ensurePrefetchSlots(int cacheLen) {
        int aligned = pageAlignUp(cacheLen);
        if (prefetchSlots != null && prefetchSlots.length >= aligned) {
            return;
        }
        if (prefetchSlots != null) {
            free(prefetchSlots);
            prefetchSlots = null;
        }
        prefetchSlots = alloc(aligned);
    }

    private int pageAlignUp(int tokens) {
        int pages = (tokens + pageSize - 1) / pageSize;
        return pages * pageSize;
    }

    /**
     * Evicts radix entries until at least {@code slotsNeeded} free slots exist,
     * or no further eviction is possible.
     */
    private void tryEvictFor(long slotsNeeded) {
        if (slotsNeeded <= 0) {
            return;
        }
        long pagesNeeded = (slotsNeeded + pageSize - 1) / pageSize;
        if (freePages.size() >= pagesNeeded) {
            return;
        }
        int tokensNeeded = (int) Math.min(Integer.MAX_VALUE,
                (pagesNeeded - freePages.size()) * (long) pageSize);
        int evicted = radix.evict(tokensNeeded, value -> {
            long[] slots = value.longArray();
            prefixEvictTokens.addAndGet(slots.length);
            free(slots);
            value.close();
        });
        if (evicted > 0) {
            logger.debug("KV radix evicted {} tokens", evicted);
        }
    }

    /**
     * Frees private slots whose request position is not in
     * {@code [retainStart, retainEnd)}.
     */
    private void freePrivateOutside(int matchedPrefix, long[] privateSlotsArr,
                                    int retainStart, int retainEnd) {
        if (privateSlotsArr == null || privateSlotsArr.length == 0) {
            return;
        }
        // privateSlots maps to request positions [matchedPrefix, capacity)
        Set<Integer> pagesToFree = new HashSet<>();
        for (int i = 0; i < privateSlotsArr.length; i++) {
            int pos = matchedPrefix + i;
            if (pos < retainStart || pos >= retainEnd) {
                pagesToFree.add((int) (privateSlotsArr[i] / pageSize));
            }
        }
        for (int page : pagesToFree) {
            freePages.addLast(page);
        }
    }

    /**
     * Ensures at least {@code pagesNeeded} pages are on the free list, evicting
     * from the radix tree when necessary.
     */
    private void ensureFreePages(int pagesNeeded) {
        if (freePages.size() >= pagesNeeded) {
            return;
        }
        int tokensNeeded = (pagesNeeded - freePages.size()) * pageSize;
        int evicted = radix.evict(tokensNeeded, value -> {
            long[] slots = value.longArray();
            prefixEvictTokens.addAndGet(slots.length);
            free(slots);
            value.close();
        });
        if (evicted > 0) {
            logger.debug("KV radix evicted {} tokens", evicted);
        }
        if (freePages.size() < pagesNeeded) {
            throw new IllegalStateException(String.format(
                    "KV cache OOM: need %d pages, have %d free", pagesNeeded, freePages.size()));
        }
    }

    /** Returns the element size in bytes for common floating dtypes. */
    static int elementSize(ScalarType dtype) {
        return switch (dtype) {
            case Float -> 4;
            case Double -> 8;
            case Half, BFloat16 -> 2;
            case Float8e4m3fn, Float8e5m2, Float8e4m3fnuz, Float8e5m2fnuz -> 1;
            default -> 2; // conservative default for quantized / uncommon types
        };
    }
}
