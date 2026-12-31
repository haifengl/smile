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
package smile.llm.engine;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smile.deep.tensor.Index;
import smile.deep.tensor.Tensor;
import smile.llm.ChatCompletion;
import smile.llm.FinishReason;
import smile.llm.GenerationListener;
import smile.llm.LanguageModel;
import smile.llm.cache.KvCacheExhaustedException;
import smile.llm.cache.KvCachePool;

/**
 * Continuous-batching inference runtime.
 *
 * <p>Fluid Injection admits work up to {@code maxInFlight} while KV pages are
 * free. Each tick prefills (optionally chunked under a token budget), then runs
 * a batched {@link ModelExecutor#decodeStep} over all decoding requests.
 * {@link GenerationHandle#abort()} Instant-Evicts queued and in-flight KV.
 *
 * <p>Optional idle admit coalesce ({@code admitCoalesceMs}) delays the first
 * admission after idle so a burst can form a uniform decode cohort; admission
 * proceeds early once {@code queued >= maxInFlight}.
 *
 * <p>When {@link ModelExecutor#supportsStepApi()} is {@code false} (test stubs),
 * the engine falls back to serial {@link LanguageModel#generate}.
 *
 * @author Haifeng Li
 */
public final class InferenceEngine implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(InferenceEngine.class);

    /** Default max new-prefill tokens per scheduler tick. */
    public static final int DEFAULT_PREFILL_TOKEN_BUDGET = 2048;
    /** Default max time a job may wait for admission before failing. */
    public static final long DEFAULT_ADMISSION_TIMEOUT_MS = 120_000L;
    /** Min interval for repeated hot-path INFO (scheduler / pressure). */
    private static final long HOT_PATH_LOG_INTERVAL_NS = TimeUnit.SECONDS.toNanos(5);

    private final ModelExecutor executor;
    private final int maxInFlight;
    private final int maxDecodeBatch;
    private final int prefillTokenBudget;
    private final long admissionTimeoutMs;
    /** Idle-wave admit delay ms; {@code 0} = disabled (default). */
    private final long admitCoalesceMs;
    /**
     * Max concurrently-decoding speculative requests before a tick falls back
     * to plain batched decode for all of them. Native MTP speculation (draft +
     * eager window verify) runs one request at a time: {@code N} concurrent
     * speculative requests cost {@code N} sequential eager forwards that tick,
     * while plain decode batches all {@code N} into one forward. Speculation
     * only wins when that per-request serialization is cheap relative to the
     * batching it gives up — i.e. at low concurrency. Above this limit,
     * speculative-flagged requests decode through the ordinary batched path
     * instead for that tick, so peak (high-concurrency) throughput never
     * regresses below the non-speculative baseline. Default {@code 1}
     * (single-stream only); see {@link #setMaxSpeculativeConcurrency}.
     */
    private volatile int maxSpeculativeConcurrency = 1;
    private final LinkedBlockingQueue<Queued> waiting = new LinkedBlockingQueue<>();
    private final Object queueLock = new Object();
    private final List<Active> active = new ArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    /** Numbers the prompts whose KV pages nothing else may match; used by the engine thread. */
    private int privateKeys;
    private final AtomicLong nextId = new AtomicLong(1);
    private final AtomicInteger queuedCount = new AtomicInteger();
    private final AtomicLong queueWaitMsTotal = new AtomicLong();
    private final AtomicLong prefillMsTotal = new AtomicLong();
    private final AtomicLong decodeMsTotal = new AtomicLong();
    private final AtomicInteger decodeBatchSamples = new AtomicInteger();
    private final Thread worker;
    private volatile boolean running = true;
    /** Nanotime of last emit per rate-limited INFO key (0 = never). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> rateLimitedLogNanos =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Creates an inference engine with default prefill budget and admission timeout.
     *
     * @param executor   model execution surface.
     * @param maxInFlight max concurrent admitted jobs ({@code smile.chat.max-batch-size}).
     */
    public InferenceEngine(ModelExecutor executor, int maxInFlight) {
        this(executor, maxInFlight, maxInFlight, DEFAULT_PREFILL_TOKEN_BUDGET,
                DEFAULT_ADMISSION_TIMEOUT_MS, 0L);
    }

    /**
     * Creates an inference engine with explicit batching budgets.
     *
     * @param executor            model execution surface.
     * @param maxInFlight         Fluid Injection cap.
     * @param maxDecodeBatch      max requests in one {@code decodeStep} ({@code <= maxInFlight}).
     * @param prefillTokenBudget  max prompt tokens prefilled per tick.
     * @param admissionTimeoutMs  fail waiting jobs after this many ms ({@code <= 0} = never).
     */
    public InferenceEngine(ModelExecutor executor, int maxInFlight, int maxDecodeBatch,
                           int prefillTokenBudget, long admissionTimeoutMs) {
        this(executor, maxInFlight, maxDecodeBatch, prefillTokenBudget, admissionTimeoutMs, 0L);
    }

    /**
     * Creates an inference engine with explicit batching and admit-coalesce settings.
     *
     * @param executor            model execution surface.
     * @param maxInFlight         Fluid Injection cap.
     * @param maxDecodeBatch      max requests in one {@code decodeStep} ({@code <= maxInFlight}).
     * @param prefillTokenBudget  max prompt tokens prefilled per tick.
     * @param admissionTimeoutMs  fail waiting jobs after this many ms ({@code <= 0} = never).
     * @param admitCoalesceMs     when idle, wait up to this many ms for a fuller queue before
     *                            the first admit ({@code 0} = off). Stops early if
     *                            {@code queued >= maxInFlight}.
     */
    public InferenceEngine(ModelExecutor executor, int maxInFlight, int maxDecodeBatch,
                           int prefillTokenBudget, long admissionTimeoutMs,
                           long admitCoalesceMs) {
        this.executor = Objects.requireNonNull(executor, "executor");
        if (maxInFlight < 1) {
            throw new IllegalArgumentException("maxInFlight must be >= 1");
        }
        if (maxDecodeBatch < 1) {
            throw new IllegalArgumentException("maxDecodeBatch must be >= 1");
        }
        if (prefillTokenBudget < 1) {
            throw new IllegalArgumentException("prefillTokenBudget must be >= 1");
        }
        if (admitCoalesceMs < 0) {
            throw new IllegalArgumentException("admitCoalesceMs must be >= 0");
        }
        this.maxInFlight = maxInFlight;
        this.maxDecodeBatch = Math.min(maxDecodeBatch, maxInFlight);
        this.prefillTokenBudget = prefillTokenBudget;
        this.admissionTimeoutMs = admissionTimeoutMs;
        this.admitCoalesceMs = admitCoalesceMs;
        this.worker = new Thread(this::loop, "smile-inference-engine");
        this.worker.setDaemon(true);
        this.worker.start();
        KvCachePool pool = executor.kvCachePool();
        logger.info("Continuous batching enabled: stepApi={} maxInFlight={} maxDecodeBatch={} "
                        + "prefillTokenBudget={} admissionTimeoutMs={} admitCoalesceMs={} "
                        + "kvSlots={} kvFree={}",
                executor.supportsStepApi(), this.maxInFlight, this.maxDecodeBatch,
                this.prefillTokenBudget, this.admissionTimeoutMs, this.admitCoalesceMs,
                pool == null ? -1 : pool.numSlots(),
                pool == null ? -1 : pool.freeSlots());
    }

    /**
     * Returns the underlying language model.
     *
     * @return underlying language model.
     */
    public LanguageModel model() {
        return executor.model();
    }

    /**
     * Returns the max in-flight generations.
     *
     * @return Fluid Injection cap.
     */
    public int maxInFlight() {
        return maxInFlight;
    }

    /**
     * Returns the max decode batch size per step.
     *
     * @return max decode batch size.
     */
    public int maxDecodeBatch() {
        return maxDecodeBatch;
    }

    /**
     * Idle admit-coalesce window in milliseconds ({@code 0} = disabled).
     * Property: {@code smile.chat.admit-coalesce-ms}.
     *
     * @return admit coalesce window in milliseconds.
     */
    public long admitCoalesceMs() {
        return admitCoalesceMs;
    }

    /**
     * Returns the max concurrently-decoding speculative requests before a
     * tick falls back to plain batched decode. Property:
     * {@code smile.chat.speculative-max-concurrency}.
     *
     * @return max speculative concurrency.
     */
    public int maxSpeculativeConcurrency() {
        return maxSpeculativeConcurrency;
    }

    /**
     * Sets the max concurrently-decoding speculative requests before a tick
     * falls back to plain batched decode for all speculative-flagged
     * requests. Lower this if per-request eager draft/verify rounds cost more
     * than the batching they give up at your measured concurrency; raise it
     * if your workload shows speculative decoding still wins at higher
     * concurrency.
     *
     * @param maxSpeculativeConcurrency max speculative concurrency ({@code >= 1}).
     */
    public void setMaxSpeculativeConcurrency(int maxSpeculativeConcurrency) {
        if (maxSpeculativeConcurrency < 1) {
            throw new IllegalArgumentException("maxSpeculativeConcurrency must be >= 1");
        }
        this.maxSpeculativeConcurrency = maxSpeculativeConcurrency;
    }

    /**
     * Returns the number of jobs waiting for admission.
     *
     * @return queued job count.
     */
    public int queueSize() {
        return queuedCount.get();
    }

    /**
     * Returns the number of jobs admitted / running on the worker.
     *
     * @return in-flight job count.
     */
    public int inFlight() {
        return inFlight.get();
    }

    /**
     * Returns free KV slots when a pool is present.
     *
     * @return free KV slots, or {@code -1} if none.
     */
    public int kvFreeSlots() {
        KvCachePool pool = executor.kvCachePool();
        return pool == null ? -1 : pool.freeSlots();
    }

    /**
     * Returns free KV pages when a pool is present.
     *
     * @return free KV pages, or {@code -1} if none.
     */
    public int kvFreePages() {
        KvCachePool pool = executor.kvCachePool();
        return pool == null ? -1 : pool.freePages();
    }

    /**
     * Returns the primary KV cache pool, or {@code null} when the model has no
     * full-attention layers. Exposed for observability (KV usage / prefix-cache
     * counters).
     *
     * @return KV cache pool, or {@code null}.
     */
    public KvCachePool kvCachePool() {
        return executor.kvCachePool();
    }

    /**
     * Returns active decode requests on the last tick (approx).
     *
     * @return approximate active decode count.
     */
    public int activeDecodeCount() {
        int n = 0;
        synchronized (active) {
            for (Active a : active) {
                if (a.phase == Phase.DECODING) {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * Returns cumulative queue wait milliseconds.
     *
     * @return total queue wait milliseconds.
     */
    public long queueWaitMsTotal() {
        return queueWaitMsTotal.get();
    }

    /**
     * Returns cumulative prefill milliseconds.
     *
     * @return total prefill milliseconds.
     */
    public long prefillMsTotal() {
        return prefillMsTotal.get();
    }

    /**
     * Returns cumulative decode-step milliseconds.
     *
     * @return total decode-step milliseconds.
     */
    public long decodeMsTotal() {
        return decodeMsTotal.get();
    }

    /**
     * Enqueues a generation request.
     *
     * @param request generation parameters.
     * @return handle with future + abort.
     */
    public GenerationHandle submit(GenerationRequest request) {
        return submit(request, h -> {});
    }

    /**
     * Enqueues a generation request.
     *
     * <p>{@code onCreated} runs after the handle exists and <em>before</em> the
     * job is visible to the worker (so listeners can bind {@code requestId}
     * without racing the first decode tokens).
     *
     * @param request   generation parameters.
     * @param onCreated callback with the new handle; must not block.
     * @return handle with future + abort.
     */
    public GenerationHandle submit(GenerationRequest request, Consumer<GenerationHandle> onCreated) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(onCreated, "onCreated");
        if (!running) {
            throw new IllegalStateException("InferenceEngine is closed");
        }
        long id = nextId.getAndIncrement();
        CompletableFuture<ChatCompletion> future = new CompletableFuture<>();
        GenerationHandle handle = new GenerationHandle(id, future);
        onCreated.accept(handle);
        Queued q = new Queued(handle, request, System.nanoTime());
        synchronized (queueLock) {
            waiting.add(q);
            queuedCount.incrementAndGet();
            queueLock.notifyAll();
        }
        return handle;
    }

    private boolean removeWaiting(Queued q) {
        synchronized (queueLock) {
            if (waiting.remove(q)) {
                queuedCount.decrementAndGet();
                return true;
            }
            return false;
        }
    }

    private Queued pollWaiting(long timeoutMs) throws InterruptedException {
        synchronized (queueLock) {
            if (waiting.isEmpty() && running && timeoutMs > 0) {
                queueLock.wait(timeoutMs);
            }
            Queued next = waiting.poll();
            if (next != null) {
                queuedCount.decrementAndGet();
            }
            return next;
        }
    }

    private void loop() {
        if (!executor.supportsStepApi()) {
            logger.warn("ModelExecutor does not support step APIs; falling back to serial "
                    + "LanguageModel.generate (no continuous batching)");
            loopLegacyGenerate();
            return;
        }
        while (running || !waiting.isEmpty() || !active.isEmpty()) {
            try {
                drainAborted();
                failTimedOutWaiting();
                admitWaiting();
                if (active.isEmpty()) {
                    boolean hasWork;
                    synchronized (queueLock) {
                        if (running) {
                            queueLock.wait(50);
                        }
                        hasWork = !waiting.isEmpty();
                    }
                    if (!hasWork) {
                        executor.idleDecodeGraphPrefetch();
                    }
                    // Idle: no emptyCache — keep caching-allocator HWM reserved
                    // (see maybeEmptyDeviceCache). Scope drain runs when the last
                    // in-flight request finishes.
                    continue;
                }
                if (anyPrefilling()) {
                    runPrefills();
                }
                assignSpeculationSlots();
                runSpeculateStep();
                runDecodeStep();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                logger.error("InferenceEngine worker error", t);
            }
        }
    }

    /** Serial generate path for stubs without step APIs. */
    private void loopLegacyGenerate() {
        while (running || !waiting.isEmpty() || inFlight.get() > 0) {
            try {
                drainAbortedFromQueue();
                Queued next = pollWaiting(50);
                if (next == null) {
                    continue;
                }
                if (next.handle.isAborted()) {
                    next.handle.future().completeExceptionally(new CancellationException("aborted"));
                    continue;
                }
                inFlight.incrementAndGet();
                try {
                    recordQueueWait(next.enqueuedAtNanos);
                    ChatCompletion result = runOneGenerate(next);
                    if (!next.handle.isAborted()) {
                        next.handle.future().complete(result);
                    } else if (!next.handle.future().isDone()) {
                        next.handle.future().completeExceptionally(new CancellationException("aborted"));
                    }
                } catch (CancellationException cancel) {
                    if (!next.handle.future().isDone()) {
                        next.handle.future().completeExceptionally(cancel);
                    }
                } catch (Throwable t0) {
                    Throwable t = asOutOfMemory(t0);
                    if (!next.handle.future().isDone()) {
                        next.handle.future().completeExceptionally(t);
                    }
                    logger.warn("Generation failed requestId={}: {}",
                            next.handle.requestId(), t.toString());
                } finally {
                    inFlight.decrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                logger.error("InferenceEngine worker error", t);
            }
        }
    }

    private void drainAborted() {
        drainAbortedFromQueue();
        Iterator<Active> it = active.iterator();
        boolean removed = false;
        while (it.hasNext()) {
            Active a = it.next();
            if (a.handle.isAborted()) {
                it.remove();
                removed = true;
                safeEvict(a);
                completeCancel(a);
                inFlight.decrementAndGet();
            }
        }
        if (removed) {
            maybeEmptyDeviceCache();
        }
    }

    private void drainAbortedFromQueue() {
        for (Queued q : waiting) {
            if (q.handle.isAborted() && removeWaiting(q)) {
                q.handle.future().completeExceptionally(new CancellationException("aborted"));
            }
        }
    }

    private void failTimedOutWaiting() {
        if (admissionTimeoutMs <= 0) {
            return;
        }
        long now = System.nanoTime();
        for (Queued q : waiting) {
            long waitedMs = (now - q.enqueuedAtNanos) / 1_000_000L;
            if (waitedMs >= admissionTimeoutMs && removeWaiting(q)) {
                q.handle.future().completeExceptionally(new IllegalStateException(
                        "admission timeout after " + waitedMs + " ms"));
            }
        }
    }

    /**
     * INFO at most once per {@link #HOT_PATH_LOG_INTERVAL_NS} per {@code key};
     * otherwise DEBUG. Use for scheduler / pressure lines that can fire every tick.
     */
    private void infoRateLimited(String key, String format, Object... args) {
        long now = System.nanoTime();
        Long prev = rateLimitedLogNanos.get(key);
        if (prev == null || now - prev >= HOT_PATH_LOG_INTERVAL_NS) {
            rateLimitedLogNanos.put(key, now);
            logger.info(format, args);
        } else if (logger.isDebugEnabled()) {
            logger.debug(format, args);
        }
    }

    /**
     * Rate-limits repeated KV-pressure INFO lines (scheduler retries every tick).
     */
    private void logKvAdmissionDeferred(int promptLen, int maxGen, int desired, String detail) {
        int free = kvFreeSlots();
        // Full-window reserve: concurrency ≈ pool / (prompt+max_tokens), not maxInFlight.
        infoRateLimited("kv-defer",
                "KV full; deferring admission (inFlight={}/{} queued={} freeSlots={}): "
                        + "request reserves {} slots (promptLen={} + maxGen={}). "
                        + "Admission needs the full prompt+max_tokens window; "
                        + "lower max_tokens to raise concurrency. ({})",
                active.size(), maxInFlight, queuedCount.get(), free,
                desired, promptLen, maxGen, detail);
    }

    /**
     * When idle with a non-empty queue, optionally wait so a parallel burst can
     * land before Fluid Injection starts prefilling the first arrivals.
     * Stops early once {@code queued >= maxInFlight}. No-op when coalesce is off
     * or work is already in flight.
     */
    private void coalesceIdleAdmission() throws InterruptedException {
        if (admitCoalesceMs <= 0 || !active.isEmpty()) {
            return;
        }
        long startedNs = System.nanoTime();
        long deadlineNs = startedNs + TimeUnit.MILLISECONDS.toNanos(admitCoalesceMs);
        synchronized (queueLock) {
            int queued = queuedCount.get();
            if (queued <= 0 || queued >= maxInFlight) {
                return;
            }
            logger.info("Admit coalesce: wait up to {}ms for cohort (queued={}/{})",
                    admitCoalesceMs, queued, maxInFlight);
            while (running && queuedCount.get() > 0 && queuedCount.get() < maxInFlight) {
                Queued head = waiting.peek();
                if (head != null && head.handle.isAborted()) {
                    break;
                }
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0) {
                    break;
                }
                long sliceNs = Math.min(remNs, TimeUnit.MILLISECONDS.toNanos(10));
                queueLock.wait(sliceNs / 1_000_000L, (int) (sliceNs % 1_000_000L));
            }
        }
        logger.info("Admit coalesce done: queued={}/{} waitedMs={}",
                queuedCount.get(), maxInFlight,
                (System.nanoTime() - startedNs) / 1_000_000L);
    }

    private void admitWaiting() throws InterruptedException {
        boolean coalesced = false;
        while (active.size() < maxInFlight) {
            Queued next = waiting.peek();
            if (next == null) {
                break;
            }
            if (next.handle.isAborted()) {
                if (removeWaiting(next)) {
                    next.handle.future().completeExceptionally(new CancellationException("aborted"));
                }
                continue;
            }
            if (active.isEmpty() && admitCoalesceMs > 0 && !coalesced) {
                coalesceIdleAdmission();
                if (!next.handle.isAborted()) {
                    coalesced = true;
                }
                continue;
            }
            LanguageModel lm = executor.model();
            int[] prompt = next.request.promptTokens();
            if (prompt == null) {
                prompt = lm.encodeChat(next.request.dialog(), next.request.chatOptions());
            }
            int promptLen = prompt.length;
            int maxGen = clampMaxGen(promptLen, next.request.maxGenLen(), lm.maxSeqLen());
            // Honor max_tokens and max-seq-len: reserve the full window. If KV cannot
            // fit it, leave the request queued (Fluid Injection waits for Instant Eviction).
            int desired = Math.min(lm.maxSeqLen(), promptLen + maxGen);
            // a multimodal prompt of a model that reuses media prefixes is keyed by its media content
            final boolean mmReuse = next.request.hasMultimodal() && executor.supportsMultimodalPrefixReuse();
            // otherwise it must not share pages at all: its ids say nothing about the media, and a
            // prompt with other media would overwrite the pages of one that still decodes from them
            final int[] keyPrompt = mmReuse ? next.request.multimodal().cacheKey()
                    : next.request.hasMultimodal() ? privateKey(prompt) : prompt;
            int kvId;
            try {
                kvId = executor.bind(keyPrompt, desired);
            } catch (KvCacheExhaustedException ex) {
                if (active.isEmpty()) {
                    // Nothing is in flight to ever release KV slots: deferring would deadlock forever.
                    removeWaiting(next);
                    next.handle.future().completeExceptionally(ex);
                    continue;
                }
                logKvAdmissionDeferred(promptLen, maxGen, desired, ex.getMessage());
                break;
            } catch (IllegalStateException | IllegalArgumentException ex) {
                String msg = ex.getMessage() == null ? "" : ex.getMessage();
                if (!active.isEmpty()
                        && (msg.contains("KV") || msg.contains("capacity") || msg.contains("exhausted"))) {
                    logKvAdmissionDeferred(promptLen, maxGen, desired, msg);
                    break;
                }
                removeWaiting(next);
                next.handle.future().completeExceptionally(ex);
                continue;
            } catch (RuntimeException ex) {
                removeWaiting(next);
                next.handle.future().completeExceptionally(ex);
                continue;
            }
            if (!removeWaiting(next)) {
                executor.evict(kvId);
                break;
            }
            recordQueueWait(next.enqueuedAtNanos);

            int boundCap = executor.boundCapacity(kvId, desired);
            int effectiveMaxGen = Math.min(maxGen, Math.max(0, boundCap - promptLen));
            int matched = executor.prefixLen(kvId);
            // Multimodal prompts must not reuse KV prefixes (vision embeds + mRoPE).
            if (next.request.hasMultimodal() && !mmReuse) {
                matched = 0;
            }
            int from = matched;
            // Keep last prompt token for next-token logits when generating.
            if (from > 0 && promptLen < boundCap && promptLen > 0) {
                from = Math.min(from, promptLen - 1);
            }
            if (from > 0) {
                // Replay exactly the tokens prefill will not process (hybrid models rebuild recurrent state from
                // them). Replaying the whole match (page-aligned, so possibly the entire prompt) and then restarting
                // prefill at promptLen - 1 would apply that token to the recurrent state twice.
                try {
                    long tw = System.nanoTime();
                    executor.warmPrefix(kvId, keyPrompt, from);
                    prefillMsTotal.addAndGet((System.nanoTime() - tw) / 1_000_000L);
                } catch (RuntimeException ex) {
                    executor.evict(kvId);
                    next.handle.future().completeExceptionally(ex);
                    continue;
                }
            }
            GenerationListener listener = next.request.listener();
            if (listener != null) {
                listener.onInputTokens(promptLen);
                listener.onCachedInputTokens(Math.min(matched, promptLen));
            }
            Active a = new Active(next.handle, next.request, prompt, kvId, from, promptLen,
                    effectiveMaxGen, boundCap, next.request.temperature(), next.request.topp(),
                    next.request.seed(), listener);
            active.add(a);
            inFlight.incrementAndGet();
            logger.info("Admitted requestId={} kvId={} promptLen={} capacity={} maxGen={} "
                            + "inFlight={}/{} queued={} kvFree={}",
                    next.handle.requestId(), kvId, promptLen, boundCap, effectiveMaxGen,
                    active.size(), maxInFlight, queuedCount.get(), kvFreeSlots());
        }
    }

    /**
     * Prefills the waiting whole prompts together when the model supports it (a prompt costs mostly per-layer launch
     * overhead that several prompts share). Returns the tokens spent; prompts not taken here go through the one-by-one path.
     */
    private int runBatchedPrefill(int budget) {
        if (!executor.supportsBatchedPrefill()) {
            return 0;
        }
        List<Active> group = new ArrayList<>();
        int tokens = 0;
        for (Active a : active) {
            if (a.phase != Phase.PREFILL || a.handle.isAborted() || a.request.hasMultimodal() || a.prefillFrom != 0
                    || a.promptLen < 1 || a.maxGenLen == 0) {
                continue;
            }
            if (!group.isEmpty() && tokens + a.promptLen > budget) {
                continue;
            }
            group.add(a);
            tokens += a.promptLen;
            if (tokens >= budget) {
                break;
            }
        }
        if (group.size() < 2) {
            return 0;
        }
        int[] ids = new int[group.size()];
        int[][] prompts = new int[group.size()][];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = group.get(i).kvRequestId;
            prompts[i] = group.get(i).prompt;
        }
        long t0 = System.nanoTime();
        Tensor[] logits;
        try {
            logits = executor.prefillBatch(ids, prompts);
        } catch (Throwable t) {
            for (Active a : group) {
                failActive(a, t);
            }
            return tokens;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        prefillMsTotal.addAndGet(ms);
        logger.info("Batched prefill of {} prompts, {} tokens, {} ms", group.size(), tokens, ms);
        for (int i = 0; i < group.size(); i++) {
            Active a = group.get(i);
            a.prefillFrom = a.promptLen;
            try (Tensor l = logits[i]) {
                sampleAndAppend(a, l);
                if (a.phase != Phase.DONE) {
                    a.phase = Phase.DECODING;
                }
            } catch (Throwable t) {
                failActive(a, t);
            }
        }
        return tokens;
    }

    private void runPrefills() {
        int budget = prefillTokenBudget;
        budget -= runBatchedPrefill(budget);
        for (Active a : active) {
            if (a.phase != Phase.PREFILL || budget <= 0) {
                continue;
            }
            if (a.handle.isAborted()) {
                continue;
            }
            int remaining = a.promptLen - a.prefillFrom;
            if (remaining <= 0) {
                a.phase = Phase.DECODING;
                a.lastToken = a.prompt[a.promptLen - 1];
                continue;
            }
            int chunk = Math.min(remaining, budget);
            int to = a.prefillFrom + chunk;
            // Multimodal: require full-prompt prefill in one shot (mRoPE + vision splice).
            if (a.request.hasMultimodal()) {
                to = a.promptLen;
                chunk = to - a.prefillFrom;
            }
            long t0 = System.nanoTime();
            try {
                Tensor logits;
                if (a.request.hasMultimodal()) {
                    logger.info("Prefill multimodal requestId={} tokens={}..{} (budget={})",
                            a.handle.requestId(), a.prefillFrom, to, prefillTokenBudget);
                    logits = executor.prefillMultimodal(
                            a.kvRequestId, a.request.multimodal(), a.prefillFrom, to);
                } else {
                    logits = executor.prefillChunk(a.kvRequestId, a.prompt, a.prefillFrom, to);
                }
                long prefillMs = (System.nanoTime() - t0) / 1_000_000L;
                prefillMsTotal.addAndGet(prefillMs);
                if (a.request.hasMultimodal()) {
                    logger.info("Prefill multimodal requestId={} finished in {} ms phase={}",
                            a.handle.requestId(), prefillMs,
                            to >= a.promptLen ? "decode-ready" : "partial");
                }
                budget -= chunk;
                a.prefillFrom = to;
                if (to < a.promptLen) {
                    continue;
                }
                // Full prompt prefilled — sample first generated token from logits.
                if (logits == null) {
                    if (a.maxGenLen == 0) {
                        finishActive(a, FinishReason.length);
                    } else {
                        a.phase = Phase.DECODING;
                        a.lastToken = a.prompt[a.promptLen - 1];
                    }
                    continue;
                }
                try (logits) {
                    if (a.maxGenLen == 0) {
                        finishActive(a, FinishReason.length);
                    } else {
                        sampleAndAppend(a, logits);
                        if (a.phase != Phase.DONE) {
                            a.phase = Phase.DECODING;
                        }
                    }
                }
            } catch (Throwable t) {
                failActive(a, t);
            }
        }
        active.removeIf(a -> a.phase == Phase.DONE);
        maybeEmptyDeviceCache();
    }

    private void runSpeculateStep() {
        List<Active> speculative = new ArrayList<>();
        for (Active a : active) {
            if (a.phase == Phase.DECODING && !a.handle.isAborted() && a.request.speculative()
                    && a.speculating) {
                speculative.add(a);
                if (speculative.size() >= maxDecodeBatch) {
                    break;
                }
            }
        }
        if (speculative.isEmpty()) {
            return;
        }
        // Uniform draft depth for this phase (plan: separate speculative phase).
        int n = speculative.get(0).request.numSpeculativeTokens();
        for (Active a : speculative) {
            if (a.request.numSpeculativeTokens() != n) {
                // Mixed depths: process only the first cohort with matching N.
                speculative.removeIf(x -> x.request.numSpeculativeTokens() != n);
                break;
            }
        }

        // Batch together every cohort member that has room for the cohort's full draft
        // window (sampling parameters may differ per request: they are applied per row when
        // the verify window is sampled); a request without that room takes the per-request
        // path.
        int maxDrafts = Math.max(1, n > 0 ? n : 3);
        List<Active> batch = new ArrayList<>();
        List<Active> singles = new ArrayList<>();
        boolean batchable = speculative.size() > 1;
        boolean overshoot = executor.speculationMayOvershoot();
        for (Active a : speculative) {
            if (batchable) {
                int remaining = Math.min(a.maxGenLen - a.completion.size(),
                        a.totalCapacity - a.promptLen - a.completion.size());
                if (remaining >= 1 && (overshoot || remaining - 1 >= maxDrafts)) {
                    batch.add(a);
                    continue;
                }
            }
            singles.add(a);
        }
        if (batch.size() == 1) {
            singles.add(batch.remove(0));
        }
        if (batch.size() > 1) {
            runSpeculateBatch(batch, maxDrafts);
        }
        for (Active a : singles) {
            runSpeculateOne(a, n);
        }
        active.removeIf(a -> a.phase == Phase.DONE);
        maybeEmptyDeviceCache();
    }

    /**
     * One speculative round for a single request — the original per-request
     * path, unchanged, used both for cohort members that don't fit a batched
     * call (non-uniform sampling params, or too close to their own generation
     * cap for the cohort's draft depth) and as the fallback when a batched
     * call throws.
     */
    private void runSpeculateOne(Active a, int n) {
        if (a.phase != Phase.DECODING || a.handle.isAborted()) {
            return;
        }
        int remaining = Math.min(a.maxGenLen - a.completion.size(),
                a.totalCapacity - a.promptLen - a.completion.size());
        if (remaining < 1) {
            return;
        }
        int maxDrafts = executor.speculationMayOvershoot() && remaining > 1
                ? Math.max(1, n > 0 ? n : 3)
                : Math.min(Math.max(1, n > 0 ? n : 3), Math.max(0, remaining - 1));
        int pos = a.promptLen + a.completion.size() - 1;
        long t0 = System.nanoTime();
        try {
            if (maxDrafts < 1) {
                // No room for draft+bonus; one plain decode (speculative jobs are
                // excluded from runDecodeStep).
                try (Tensor logits = executor.decodeStep(
                        new int[]{a.kvRequestId},
                        new int[]{a.lastToken},
                        new int[]{pos})) {
                    sampleAndAppend(a, logits);
                }
                return;
            }
            int[][] accepted = executor.speculateStep(
                    new int[]{a.kvRequestId},
                    new int[]{a.lastToken},
                    new int[]{pos},
                    maxDrafts,
                    a.temperature,
                    a.topp,
                    a.minp);
            long decodeMs = (System.nanoTime() - t0) / 1_000_000L;
            decodeMsTotal.addAndGet(decodeMs);
            if (accepted == null || accepted.length == 0 || accepted[0] == null) {
                return;
            }
            emitAccepted(a, accepted[0]);
        } catch (UnsupportedOperationException unsupported) {
            // No MTP head — one plain decode step for this request.
            logger.debug("speculateStep unsupported; plain decode: {}",
                    unsupported.toString());
            int fallbackPos = a.promptLen + a.completion.size() - 1;
            try (Tensor logits = executor.decodeStep(
                    new int[]{a.kvRequestId},
                    new int[]{a.lastToken},
                    new int[]{fallbackPos})) {
                sampleAndAppend(a, logits);
            } catch (Throwable t) {
                failActive(a, t);
            }
        } catch (Throwable t) {
            failActive(a, t);
        }
    }

    /**
     * Batched counterpart of {@link #runSpeculateOne}: one draft+verify round
     * for the whole {@code batch} in a single {@code executor.speculateStep}
     * call (real cross-request batching, mirroring how {@code runDecodeStep}
     * already batches its own forward). Callers guarantee every member shares
     * sampling params and has room for {@code maxDrafts}. Falls back to
     * {@link #runSpeculateOne} per member if the executor doesn't support
     * batched speculation (e.g. no MTP head loaded) — zero regression risk.
     */
    private void runSpeculateBatch(List<Active> batch, int maxDrafts) {
        // the batched call carries no min-p threshold
        if (batch.stream().anyMatch(a -> a.minp > 0)) {
            batch.forEach(a -> runSpeculateOne(a, maxDrafts));
            return;
        }
        int b = batch.size();
        int[] requestIds = new int[b];
        int[] lastTokens = new int[b];
        int[] positions = new int[b];
        double[] temperatures = new double[b];
        double[] topps = new double[b];
        for (int i = 0; i < b; i++) {
            Active a = batch.get(i);
            requestIds[i] = a.kvRequestId;
            lastTokens[i] = a.lastToken;
            positions[i] = a.promptLen + a.completion.size() - 1;
            temperatures[i] = a.temperature;
            topps[i] = a.topp;
        }
        long t0 = System.nanoTime();
        try {
            int[][] accepted = executor.speculateStep(
                    requestIds, lastTokens, positions, maxDrafts, temperatures, topps);
            long decodeMs = (System.nanoTime() - t0) / 1_000_000L;
            decodeMsTotal.addAndGet(decodeMs);
            if (accepted == null) {
                return;
            }
            for (int i = 0; i < b; i++) {
                if (i >= accepted.length || accepted[i] == null) {
                    continue;
                }
                emitAccepted(batch.get(i), accepted[i]);
            }
        } catch (UnsupportedOperationException unsupported) {
            logger.debug("speculateStep (batched) unsupported; falling back per-request: {}",
                    unsupported.toString());
            for (Active a : batch) {
                runSpeculateOne(a, maxDrafts);
            }
        } catch (Throwable t) {
            for (Active a : batch) {
                failActive(a, t);
            }
        }
    }

    private void runDecodeStep() {
        // Mirrors the same threshold check runSpeculateStep just made: when
        // speculative concurrency exceeded the limit this tick, runSpeculateStep
        // skipped every speculative-flagged request untouched, so pick them up
        // here instead (batched with everyone else) rather than stalling a tick.
        List<Active> decoding = new ArrayList<>();
        for (Active a : active) {
            boolean eligible = a.phase == Phase.DECODING && !a.handle.isAborted()
                    && (!a.request.speculative() || !a.speculating);
            if (eligible) {
                decoding.add(a);
                if (decoding.size() >= maxDecodeBatch) {
                    break;
                }
            }
        }
        if (decoding.isEmpty()) {
            return;
        }
        int b = decoding.size();
        int prefills = 0;
        for (Active a : active) {
            if (a.phase == Phase.PREFILL) {
                prefills++;
            }
        }
        int[] ids = new int[b];
        int[] toks = new int[b];
        int[] positions = new int[b];
        int minPos = Integer.MAX_VALUE;
        int maxPos = Integer.MIN_VALUE;
        for (int i = 0; i < b; i++) {
            Active a = decoding.get(i);
            ids[i] = a.kvRequestId;
            toks[i] = a.lastToken;
            // Write position of the last generated (or first sampled) token.
            positions[i] = a.promptLen + a.completion.size() - 1;
            minPos = Math.min(minPos, positions[i]);
            maxPos = Math.max(maxPos, positions[i]);
        }
        logger.debug("Decode step: batch={} positions=[{}..{}] inFlight={} prefilling={} queued={} kvFree={}",
                b, minPos, maxPos, active.size(), prefills, queuedCount.get(), kvFreeSlots());
        DecodeStepTiming.begin();
        long tStep = System.nanoTime();
        try (Tensor logits = executor.decodeStep(ids, toks, positions)) {
            long tSample = System.nanoTime();
            boolean batchSample = b > 1 && uniformSampling(decoding);
            if (batchSample) {
                Active first = decoding.get(0);
                int[] sampled = Sampling.sampleTokenIds(logits, first.temperature, first.topp,
                        first.minp);
                for (int i = 0; i < b; i++) {
                    Active a = decoding.get(i);
                    if (a.phase != Phase.DECODING) {
                        continue;
                    }
                    if (a.handle.isAborted()) {
                        safeEvict(a);
                        a.phase = Phase.DONE;
                        completeCancel(a);
                        inFlight.decrementAndGet();
                        continue;
                    }
                    try {
                        appendToken(a, sampled[i]);
                    } catch (Throwable t) {
                        failActive(a, t);
                    }
                }
            } else {
                for (int i = 0; i < b; i++) {
                    Active a = decoding.get(i);
                    if (a.phase != Phase.DECODING) {
                        continue;
                    }
                    if (a.handle.isAborted()) {
                        safeEvict(a);
                        a.phase = Phase.DONE;
                        completeCancel(a);
                        inFlight.decrementAndGet();
                        continue;
                    }
                    try {
                        if (b == 1) {
                            sampleAndAppend(a, logits);
                        } else {
                            try (var row = Index.of(i);
                                 Tensor sliced = logits.get(row);
                                 Tensor rowLogits = sliced.unsqueeze(0)) {
                                sampleAndAppend(a, rowLogits);
                            }
                        }
                    } catch (Throwable t) {
                        failActive(a, t);
                    }
                }
            }
            long sampleEnd = System.nanoTime();
            DecodeStepTiming timing = DecodeStepTiming.current();
            if (timing != null) {
                timing.sampleNs = sampleEnd - tSample;
            }
            long decodeMs = (sampleEnd - tStep) / 1_000_000L;
            decodeMsTotal.addAndGet(decodeMs);
            decodeBatchSamples.incrementAndGet();
            if (decodeMs > 0) {
                if (timing != null && timing.profile != null) {
                    var p = timing.profile;
                    infoRateLimited("decode-latency",
                            "Decode step: batch={} ms={} msPerTok={} tokPerSec={} "
                                    + "(prep={} forward={} tpBarrier={} slowestRank={} logits={} sample={}) "
                                    + "profile(embed={} fullAttn={} linearAttn={} mlp={} nccl={} lmHead={}) "
                                    + "delta(proj={} conv={} gate={} recurrent={} out={})",
                            b, decodeMs, String.format("%.2f", decodeMs / (double) b),
                            String.format("%.1f", b * 1000.0 / decodeMs),
                            timing.prepMs(), timing.forwardMs(), timing.tpBarrierMs(),
                            timing.slowestRankMs(), timing.logitsMs(), timing.sampleMs(),
                            p.embedMs(), p.fullAttnMs(), p.linearAttnMs(),
                            p.mlpMs(), p.ncclMs(), p.lmHeadMs(),
                            p.deltaProjMs(), p.deltaConvMs(), p.deltaGateMs(),
                            p.deltaRecurrentMs(), p.deltaOutMs());
                } else if (timing != null) {
                    infoRateLimited("decode-latency",
                            "Decode step: batch={} ms={} msPerTok={} tokPerSec={} "
                                    + "(prep={} forward={} tpBarrier={} slowestRank={} logits={} sample={})",
                            b, decodeMs, String.format("%.2f", decodeMs / (double) b),
                            String.format("%.1f", b * 1000.0 / decodeMs),
                            timing.prepMs(), timing.forwardMs(), timing.tpBarrierMs(),
                            timing.slowestRankMs(), timing.logitsMs(), timing.sampleMs());
                } else {
                    infoRateLimited("decode-latency",
                            "Decode step: batch={} ms={} msPerTok={} tokPerSec={}",
                            b, decodeMs, String.format("%.2f", decodeMs / (double) b),
                            String.format("%.1f", b * 1000.0 / decodeMs));
                }
            }
        } catch (Throwable t) {
            for (Active a : decoding) {
                if (a.phase != Phase.DONE) {
                    failActive(a, t);
                }
            }
        } finally {
            DecodeStepTiming.clear();
        }
        active.removeIf(a -> a.phase == Phase.DONE);
        maybeEmptyDeviceCache();
    }

    private static boolean uniformSampling(List<Active> decoding) {
        Active first = decoding.get(0);
        for (Active a : decoding) {
            if (a.temperature != first.temperature || a.topp != first.topp || a.minp != first.minp || a.seed != 0) {
                return false;
            }
        }
        return true;
    }

    private boolean anyPrefilling() {
        for (Active a : active) {
            if (a.phase == Phase.PREFILL && !a.handle.isAborted()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gives each speculative-flagged request, in arrival order, a sticky speculation slot while
     * fewer than {@link #maxSpeculativeConcurrency} requests hold one; later arrivals use batched
     * plain decode for their whole life. Slots are sticky because a request that takes even one
     * plain decode step loses its MTP draft history (see {@code Qwen.decodeStep}), so rotating
     * requests in and out of speculation would silently end it for all of them; a slot is freed
     * when its holder finishes and goes to the next request that reaches decode.
     */
    /**
     * Whether a speculative-flagged request may actually speculate. A sampled request with a fixed
     * seed (temperature &gt; 0, seed != 0) is excluded: plain decode seeds the RNG at its first token so
     * it is reproducible, which a speculative round (it consumes the RNG differently) cannot honour.
     * Greedy requests ignore the seed.
     */
    private boolean speculationAllowed(Active a) {
        if (a.minp > 0 && a.temperature > 0 && !executor.speculatesMinP()) {
            return false;
        }
        return !(a.seed != 0 && a.temperature > 0);
    }

    private void assignSpeculationSlots() {
        if (executor.speculationSwitchable()) {
            // the executor keeps drafts valid through plain steps: speculate this tick iff few enough requests decode
            int eligible = 0;
            for (Active a : active) {
                if (a.phase == Phase.DECODING && !a.handle.isAborted() && a.request.speculative() && speculationAllowed(a)) {
                    eligible++;
                }
            }
            boolean on = eligible <= maxSpeculativeConcurrency;
            for (Active a : active) {
                if (a.phase == Phase.DECODING && a.request.speculative()) {
                    a.specAssigned = true;
                    a.speculating = on && speculationAllowed(a);
                }
            }
            return;
        }
        int held = 0;
        for (Active a : active) {
            if (a.specAssigned && a.speculating && a.phase != Phase.DONE && !a.handle.isAborted()) {
                held++;
            }
        }
        for (Active a : active) {
            if (a.specAssigned || a.phase != Phase.DECODING || !a.request.speculative()) {
                continue;
            }
            a.specAssigned = true;
            if (speculationAllowed(a) && held < maxSpeculativeConcurrency) {
                a.speculating = true;
                held++;
            }
        }
    }

    private void sampleAndAppend(Active a, Tensor logitsRow) {
        if (a.seed != 0 && a.completion.isEmpty()) {
            smile.torch.smile_torch_h.smile_manual_seed(a.seed);
        }
        int token;
        if (a.temperature <= 0) {
            token = Sampling.sampleGreedyTokenId(logitsRow);
        } else if (a.minp > 0) {
            token = Sampling.sampleTokenIds(logitsRow, a.temperature, a.topp, a.minp)[0];
        } else {
            try (Tensor next = Sampling.sampleNext(logitsRow, a.temperature, a.topp);
                 Tensor cpu = next.to(smile.deep.tensor.Device.CPU())) {
                token = (int) cpu.longArray()[0];
            }
        }
        appendToken(a, token);
    }

    /**
     * Delivers the tokens a speculative round accepted for one request, isolating that request:
     * a client that disconnected mid-round (its response publisher is closed, so delivering throws)
     * or any other per-request emission failure ends only that request, never the whole cohort.
     * Mirrors the per-row handling in {@link #runDecodeStep}.
     */
    private void emitAccepted(Active a, int[] tokens) {
        if (a.phase != Phase.DECODING) {
            return;
        }
        if (a.handle.isAborted()) {
            safeEvict(a);
            a.phase = Phase.DONE;
            completeCancel(a);
            inFlight.decrementAndGet();
            return;
        }
        try {
            for (int tok : tokens) {
                if (a.phase != Phase.DECODING) {
                    break;
                }
                appendToken(a, tok);
            }
        } catch (Throwable t) {
            failActive(a, t);
        }
    }

    private void appendToken(Active a, int token) {
        if (isStop(token)) {
            // Do not stream or keep stop specials (e.g. <|im_end|>) in completion text.
            finishActive(a, FinishReason.stop);
            return;
        }
        a.completion.add(token);
        a.lastToken = token;
        if (a.listener != null) {
            a.listener.onGeneratedTokens(1);
        }
        a.streamer.accept(token);
        a.streamer.maybeEmit(a.listener, false);
        if (a.completion.size() >= a.maxGenLen
                || a.promptLen + a.completion.size() >= a.totalCapacity) {
            finishActive(a, FinishReason.length);
        }
    }

    private boolean isStop(int token) {
        for (int s : executor.stopTokens()) {
            if (s == token) {
                return true;
            }
        }
        return false;
    }

    private void finishActive(Active a, FinishReason reason) {
        int[] completion = a.completion.stream().mapToInt(Integer::intValue).toArray();
        a.streamer.maybeEmit(a.listener, true);
        String text;
        try {
            // Skip chat specials (<|im_end|>, …) so they never enter API content.
            text = executor.tryDecode(completion, true);
        } catch (Exception e) {
            text = executor.decode(completion);
        }
        ChatCompletion result = new ChatCompletion(
                executor.model().name(), text, a.prompt, completion, reason, null);
        result = smile.llm.tool.ToolCallPostProcessor.apply(result, a.request.chatOptions());
        try {
            executor.finish(a.kvRequestId, concat(a.prompt, completion));
        } catch (Throwable t) {
            logger.debug("finishRequest failed: {}", t.toString());
            safeEvict(a);
        }
        a.phase = Phase.DONE;
        a.kvRequestId = -1;
        if (!a.handle.future().isDone()) {
            a.handle.future().complete(result);
        }
        inFlight.decrementAndGet();
    }

    /**
     * A CUDA out of memory in any model fails only the request that hit it, with a message that says what to change
     * (HTTP 503); other failures are kept as they are.
     */
    static Throwable asOutOfMemory(Throwable t) {
        if (t instanceof smile.llm.GpuMemoryException) {
            return t;
        }
        for (Throwable c = t; c != null; c = c.getCause()) {
            String m = c.getMessage();
            if (m != null && m.toLowerCase(java.util.Locale.ROOT).contains("out of memory")) {
                return new smile.llm.GpuMemoryException("the GPU memory left after loading the model and the KV cache is not "
                        + "enough for this request; other requests are not affected. Fewer concurrent requests, a shorter prompt "
                        + "or a lower smile.chat.max-batch-size may work", t);
            }
        }
        return t;
    }

    private void failActive(Active a, Throwable t0) {
        Throwable t = asOutOfMemory(t0);
        safeEvict(a);
        a.phase = Phase.DONE;
        a.kvRequestId = -1;
        if (!a.handle.future().isDone()) {
            a.handle.future().completeExceptionally(t);
        }
        inFlight.decrementAndGet();
        logger.warn("Generation failed requestId={}: {}", a.handle.requestId(), t.toString());
    }

    private void completeCancel(Active a) {
        if (!a.handle.future().isDone()) {
            a.handle.future().completeExceptionally(new CancellationException("aborted"));
        }
    }

    private void safeEvict(Active a) {
        if (a.kvRequestId > 0) {
            try {
                executor.evict(a.kvRequestId);
            } catch (Throwable t) {
                logger.debug("evict failed: {}", t.toString());
            }
            a.kvRequestId = -1;
        }
    }

    /**
     * Drains leftover tensor scopes when the last in-flight request finishes.
     *
     * <p>Does <em>not</em> call {@code emptyCache}. Returning free blocks to the
     * driver between idle requests only thrashs the lead GPU's nvidia-smi
     * footprint (sampling / logits scratch lives on rank 0): reserved memory
     * drops, then the next request re-reserves a slightly different amount.
     * Peer TP ranks already stay flat at their caching-allocator HWM because
     * their live tensors (weights + KV) dominate. Keeping reserved blocks on
     * rank 0 matches that behavior and avoids allocate/free churn.
     */
    private void maybeEmptyDeviceCache() {
        if (!active.isEmpty()) {
            return;
        }
        KvCachePool pool = executor.kvCachePool();
        if (pool == null || pool.boundRequestCount() != 0) {
            return;
        }
        try {
            int leaked = smile.deep.tensor.Tensor.clearScopes();
            if (leaked > 0) {
                logger.warn("InferenceEngine drained {} leftover Tensor AutoScope(s) after last request",
                        leaked);
            }
            smile.deep.tensor.Device device = pool.device();
            if (device != null) {
                logCudaMemory(device, "idle after last request");
            }
        } catch (Throwable t) {
            logger.debug("post-request scope drain skipped: {}", t.toString());
        }
    }

    private static void logCudaMemory(smile.deep.tensor.Device device, String when) {
        if (device == null || !device.isCUDA() || !logger.isInfoEnabled()) {
            return;
        }
        try {
            int idx = device.index();
            long[] mem = smile.torch.Native.cudaMemGetInfo(idx);
            long[] alloc = smile.torch.Native.cudaAllocatorStats(idx);
            logger.info("InferenceEngine {}: freeMiB={} allocatedMiB={} reservedMiB={}",
                    when,
                    mem[0] / (1024 * 1024),
                    alloc[0] / (1024 * 1024),
                    alloc[1] / (1024 * 1024));
        } catch (RuntimeException e) {
            logger.debug("InferenceEngine cuda memory log failed at {}: {}", when, e.toString());
        }
    }

    private void recordQueueWait(long enqueuedAtNanos) {
        queueWaitMsTotal.addAndGet(Math.max(0L, (System.nanoTime() - enqueuedAtNanos) / 1_000_000L));
    }

    /**
     * The prompt with its first id replaced by one that no other prompt has. Pages
     * match from the start, so no page of the prompt is then found in the cache.
     */
    private int[] privateKey(int[] prompt) {
        int[] key = prompt.clone();
        if (key.length > 0) {
            // negative: neither a token id nor a key of media content
            key[0] = Integer.MIN_VALUE + (privateKeys++ & 0x3fffffff);
        }
        return key;
    }

    private static int clampMaxGen(int promptLen, int maxGenLen, int maxSeqLen) {
        int maxAllowed = Math.max(0, maxSeqLen - promptLen);
        if (maxGenLen > maxAllowed) {
            maxGenLen = maxAllowed;
        }
        return Math.max(0, maxGenLen);
    }

    private static int[] concat(int[] prompt, int[] completion) {
        int[] seq = new int[prompt.length + completion.length];
        System.arraycopy(prompt, 0, seq, 0, prompt.length);
        System.arraycopy(completion, 0, seq, prompt.length, completion.length);
        return seq;
    }

    private ChatCompletion runOneGenerate(Queued job) {
        LanguageModel lm = executor.model();
        GenerationRequest request = job.request;
        int[] tokens = request.promptTokens();
        if (tokens == null) {
            tokens = lm.encodeChat(request.dialog(), request.chatOptions());
        }
        if (request.minp() > 0) {
            throw new IllegalArgumentException("this model does not support min_p");
        }
        ChatCompletion result = lm.generate(tokens, request.maxGenLen(), request.temperature(),
                request.topp(), request.logprobs(), request.seed(), request.listener(),
                job.handle::isAborted);
        return smile.llm.tool.ToolCallPostProcessor.apply(result, request.chatOptions());
    }

    @Override
    public void close() {
        running = false;
        synchronized (queueLock) {
            queueLock.notifyAll();
        }
        worker.interrupt();
        try {
            worker.join(5_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (queueLock) {
            for (Queued q : waiting) {
                q.handle.future().completeExceptionally(
                        new IllegalStateException("InferenceEngine closed"));
            }
            waiting.clear();
            queuedCount.set(0);
        }
        for (Active a : active) {
            safeEvict(a);
            if (!a.handle.future().isDone()) {
                a.handle.future().completeExceptionally(
                        new IllegalStateException("InferenceEngine closed"));
            }
        }
        active.clear();
        inFlight.set(0);
    }

    private enum Phase { PREFILL, DECODING, DONE }

    private record Queued(GenerationHandle handle, GenerationRequest request, long enqueuedAtNanos) {}

    private final class Active {
        final GenerationHandle handle;
        final GenerationRequest request;
        final int[] prompt;
        int kvRequestId;
        /** Whether the sticky speculation slot decision has been made (see assignSpeculationSlots). */
        boolean specAssigned;
        /** Holds one of the {@code maxSpeculativeConcurrency} speculation slots for its whole life. */
        boolean speculating;
        int prefillFrom;
        final int promptLen;
        final int maxGenLen;
        final int totalCapacity;
        final double temperature;
        final double topp;
        final double minp;
        final long seed;
        final GenerationListener listener;
        final List<Integer> completion = new ArrayList<>();
        final TextStreamer streamer;
        Phase phase = Phase.PREFILL;
        int lastToken;

        Active(GenerationHandle handle, GenerationRequest request, int[] prompt, int kvRequestId,
               int prefillFrom, int promptLen, int maxGenLen, int totalCapacity,
               double temperature, double topp, long seed, GenerationListener listener) {
            this.handle = handle;
            this.request = request;
            this.prompt = prompt;
            this.kvRequestId = kvRequestId;
            this.prefillFrom = prefillFrom;
            this.promptLen = promptLen;
            this.maxGenLen = maxGenLen;
            this.totalCapacity = totalCapacity;
            this.temperature = temperature;
            this.topp = topp;
            this.minp = request.minp();
            this.seed = seed;
            this.listener = listener;
            this.streamer = new TextStreamer(Math.max(1, maxGenLen), (tokens, skip) -> {
                try {
                    return executor.tryDecode(tokens, skip);
                } catch (java.nio.charset.CharacterCodingException e) {
                    throw new RuntimeException(e);
                }
            });
            this.lastToken = promptLen > 0 ? prompt[promptLen - 1] : 0;
        }
    }
}
