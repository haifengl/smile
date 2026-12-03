/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.chat;

import java.util.Optional;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;

/**
 * Configuration for the LLM chat completion service.
 * All properties are prefixed with {@code smile.chat}.
 *
 * <p>The SentencePiece tokenizer is resolved next to the checkpoint
 * ({@code original/tokenizer.model}, {@code tokenizer.model}, or
 * {@code tokenizer.json}); there is no
 * separate tokenizer path property.
 *
 * @author Haifeng Li
 */
@ConfigMapping(prefix = "smile.chat")
public interface ChatServiceConfig {
    /**
     * Optional local HF-layout checkpoint directory, or a Hugging Face repository id
     * ({@code owner/name}). When omitted or blank, no chat model is loaded and the
     * chat completions API remains unavailable (HTTP 503).
     */
    Optional<String> model();

    /**
     * Optional public model name advertised by {@code /v1/models} and matched against
     * the {@code model} field in {@code /v1/chat/completions} requests, analogous to
     * vLLM's {@code --served-model-name}.
     *
     * <p>When omitted or blank, defaults to the Hugging Face repository id or local
     * directory name derived from {@link #model()}.
     *
     * <p>Property: {@code smile.chat.served-model-name}.
     */
    Optional<String> servedModelName();

    /**
     * Maximum sequence length in tokens (prompt + output), analogous to vLLM
     * {@code --max-model-len} / SGLang {@code --context-length}.
     *
     * <p>{@code <= 0} (the default) means auto: at model load, replace with
     * {@code max_position_embeddings} from the model {@code config.json} before
     * any request is served. {@link smile.llm.LanguageModel#maxSeqLen()} always
     * returns that positive resolved value. Set an explicit positive value to
     * cap context below the model default (recommended for large-window models
     * such as Qwen3.5).
     */
    @WithDefault("0")
    int maxSeqLen();

    /**
     * Maximum in-flight chat generations for {@link smile.llm.engine.InferenceEngine}
     * (Fluid Injection cap). Each HTTP chat completion is one request; this is
     * not a static multi-prompt batch size. Defaults to {@code 1}.
     */
    @WithDefault("1")
    int maxBatchSize();

    /**
     * Max requests in one GPU {@code decodeStep}. Defaults to {@code 0} meaning
     * the same as {@link #maxBatchSize()}. Set lower to cap decode batching
     * independently of Fluid Injection admission.
     */
    @WithDefault("0")
    int maxDecodeBatch();

    /**
     * Max prompt tokens prefilled per scheduler tick (chunked prefill budget).
     * Long prompts yield to decode so short requests are not stalled.
     */
    @WithDefault("2048")
    int prefillTokenBudget();

    /**
     * Max milliseconds a job may wait for KV admission before the future fails.
     * {@code 0} waits indefinitely (until Instant Eviction frees capacity).
     */
    @WithDefault("120000")
    long admissionTimeoutMs();

    /**
     * When the engine is idle ({@code inFlight == 0}) and the wait queue is
     * non-empty, delay the first admission by up to this many milliseconds so a
     * parallel client burst can form a uniform decode cohort. Admission proceeds
     * early once {@code queued >= maxBatchSize}. {@code 0} (default) disables
     * coalesce — preferred for interactive latency; set e.g. {@code 50} for
     * parallel load-test waves.
     *
     * <p>Property: {@code smile.chat.admit-coalesce-ms}.
     */
    @WithDefault("0")
    long admitCoalesceMs();

    /**
     * SGLang {@code --mem-fraction-static}: fraction {@code y} of <em>total</em>
     * GPU memory reserved for the static region (model weights, DeltaNet state
     * pools, and KV cache). The remainder {@code (1 − y) × total} stays free for
     * dynamic activations. KV slots are {@code staticBudget − used}, then capped
     * at {@code maxBatchSize × maxSeqLen}. Defaults to {@code 0.85}.
     *
     * <p>The KV pool is allocated once and never grows per request. When free
     * slots are insufficient for the requested prompt+generation length,
     * generation stops early and returns partial output with
     * {@code finish_reason=length}.
     */
    @WithDefault("0.85")
    double memFractionStatic();

    /**
     * CUDA device index or comma-separated TP device list
     * (e.g. {@code 0} or {@code 0,7}). A single value is the sole / base
     * device; multiple values define the tensor-parallel ranks in order.
     * Defaults to {@code 0}.
     */
    @WithDefault("0")
    String devices();

    /**
     * Optional CUDA device index for the vision tower (supported by MiniMax,
     * GLM-5.3, and Inkling-2; ignored with an info log when a checkpoint has
     * no vision encoder). May be one of {@link #devices()} or an external GPU
     * outside the TP group. When unset on multi-GPU setups, the vision tower
     * is auto-balanced away from rank 0 and from the DSpark draft (rank 2 with three or
     * more GPUs, rank 0 with two) so vision and DSpark do not compete for the same GPU's
     * KV headroom.
     *
     * <p>Property: {@code smile.chat.vision.device} (env {@code SMILE_CHAT_VISION_DEVICE}).
     */
    @WithName("vision.device")
    Optional<Integer> visionDevice();

    /**
     * Optional CUDA device index for the DSpark/speculative draft head (supported
     * by MiniMax, DeepSeek-V4.1, and Inkling-2; GLM-5.3's MTP layer is TP/EP-sharded
     * across {@link #devices()}). May be one of {@link #devices()} or an external GPU
     * outside the TP group. When unset on multi-GPU setups, auto-balanced away from
     * rank 0 and from {@link #visionDevice()} (typically rank 1); DeepSeek-V4.1 instead
     * shards the draft's experts over all ranks unless this is set. When pinned, the
     * whole draft is hosted on that device.
     *
     * <p>Property: {@code smile.chat.dspark.device} (env {@code SMILE_CHAT_DSPARK_DEVICE}).
     */
    @WithName("dspark.device")
    Optional<Integer> dsparkDevice();

    /**
     * Server-wide default sampling temperature for requests that do not set one. Precedence for a
     * request: its own {@code temperature}, then this property, then {@code temperature} from the
     * checkpoint's {@code generation_config.json}, then {@code 1.0}. Must be {@code >= 0}
     * ({@code 0} is greedy); an invalid value is ignored with a warning.
     *
     * <p>Property: {@code smile.chat.temperature} (env {@code SMILE_CHAT_TEMPERATURE}).
     */
    Optional<Double> temperature();

    /**
     * Server-wide default nucleus-sampling threshold for requests that do not set {@code top_p}.
     * Same precedence as {@link #temperature()}: request, this property, {@code top_p} from
     * {@code generation_config.json}, then {@code 1.0} (no truncation). Must be in {@code (0, 1]}.
     *
     * <p>Property: {@code smile.chat.top-p} (env {@code SMILE_CHAT_TOP_P}).
     */
    @WithName("top-p")
    Optional<Double> topP();

    /**
     * Tensor-parallel size. When greater than 1 and {@link #devices()} has a
     * single entry {@code d}, ranks use consecutive devices
     * {@code d .. d+tensorParallelSize-1}. When {@link #devices()} lists
     * multiple indices, that list length must equal this size (or this may
     * stay at {@code 1} and the list length defines the TP world size).
     * Defaults to {@code 1}.
     */
    @WithDefault("1")
    int tensorParallelSize();

    /**
     * Pipeline-parallel size. Must remain {@code 1} until multi-node PP lands.
     * Defaults to {@code 1}.
     */
    @WithDefault("1")
    int pipelineParallelSize();

    /**
     * Concurrent safetensors shard download / loader threads. Each download
     * worker fetches one shard; each loader worker reads one shard onto CPU
     * then fans weights out to TP ranks (peak host RAM during load scales
     * roughly as {@code threads × shard size}). {@code 0} (default) means auto:
     * {@code min(8, availableProcessors)}, then capped by the number of shard
     * files.
     */
    @WithDefault("0")
    int modelLoaderThreads();

    /**
     * Attention kernel backend: {@code flashinfer} (paged CSR attention) or
     * {@code torch_native} (LibTorch SDPA). Defaults to {@code flashinfer};
     * if FlashInfer is unavailable in {@code libsmile_torch}, the service
     * falls back to {@code torch_native} at startup.
     */
    @WithDefault("flashinfer")
    String attentionBackend();

    /**
     * Optional FlashInfer AOT / jit-cache directory (unused by the kernels, which are compiled into
     * libsmile_torch; the GPU images no longer bundle one). Unset means auto-resolve
     * ({@code /opt/flashinfer/aot}, env, then cache-dir) and is fine when none exists.
     */
    Optional<String> flashinferAotDir();

    /**
     * Directory searched for an extracted {@code aot} jit-cache. Unset uses {@code ~/.cache/smile/flashinfer}.
     */
    Optional<String> flashinferCacheDir();

    /**
     * Deprecated, ignored (a warning is logged when true): runtime download of the jit-cache was removed.
     */
    @WithDefault("false")
    boolean flashinferDownload();

    /**
     * Deprecated, ignored: was the CUDA tag of the downloaded jit-cache wheel.
     */
    @WithDefault("cu134")
    String flashinferCudaTag();

    /**
     * When FlashInfer cannot be installed, fall back to {@code torch_native}.
     */
    @WithDefault("true")
    boolean flashinferAllowTorchFallback();

    /**
     * Weight quantization GEMM backend: {@code auto} (detect from checkpoint + GPU),
     * {@code dense}, {@code fp8}, {@code nvfp4}, or {@code marlin}.
     *
     * <p>Property: {@code smile.chat.quantization}. {@code auto} selects FP8/NVFP4
     * on Hopper/Blackwell for native checkpoints, Marlin on Ampere/Ada for GPTQ/AWQ,
     * and dense otherwise. GPTQ/AWQ on Hopper+ fails fast (no silent Marlin).
     */
    @WithDefault("auto")
    String quantization();

    /**
     * When {@code true}, parse Qwen3 XML tool calls from assistant output when
     * the request includes {@code tools}.
     */
    @WithDefault("true")
    boolean toolCallingEnabled();

    /**
     * Enable speculative decoding: native MTP for Qwen3.5/3.8 when MTP weights are present, DSpark for
     * MiniMax-M3.1 when the checkpoint ships its {@code dspark/} draft (ignored, with an info message,
     * for every other model). On by default: it is lossless
     * up to bf16 near-tie flips, about 2x faster for a lone request, and 1.1-1.4x faster in
     * aggregate up to 48 concurrent requests. It costs about 0.1 GB of GPU memory per
     * speculating request; see {@link #speculativeMaxConcurrency()}. Set to {@code false} to
     * use plain decoding only.
     *
     * <p>Property: {@code smile.chat.speculative}.
     */
    @WithDefault("true")
    boolean speculative();

    /**
     * Draft depth for MTP speculation. {@code 0} uses the model default
     * (typically 2–3 from HF config). Capped at 7.
     *
     * <p>Property: {@code smile.chat.speculative-tokens}.
     */
    @WithDefault("0")
    int speculativeTokens();

    /**
     * Maximum number of requests that speculate (MTP draft + verify) at the same time.
     * Speculating requests are drafted and verified together as one batched forward per
     * round, each keeping its own persistent draft-head context; every other request uses
     * plain batched decode. A request holds a speculation slot for its whole life (a slot is
     * handed to the next arrival when its holder finishes), so under load the first
     * {@code N} requests speculate and later ones simply decode normally (with the limit at
     * {@code 0}, all of them speculate).
     *
     * <p>Batched speculation was measured faster than plain decode at every concurrency
     * tested (1.1x-1.35x aggregate from 2 to 48 concurrent requests, 2x for one request on
     * Qwen3.8-27B, TP=4, A100 40 GB). Each speculating request additionally costs roughly
     * 0.1 GB of DeltaNet checkpoint memory per GPU for a 27B hybrid model, so raising this
     * toward {@code max-batch-size} on a nearly fully reserved GPU needs a lower
     * {@code smile.chat.mem-fraction-static} (the engine falls back to plain decode, with a
     * warning, if the checkpoint buffers do not fit).
     *
     * <p>{@code 0} (the default) means no limit beyond {@code max-batch-size}: every request
     * speculates, which measured best at high concurrency (speculating only part of a large
     * cohort forfeits the batching efficiency plain decode has there). Set a positive value to
     * bound the DeltaNet checkpoint memory, or {@code 1} to speculate only for a lone request.
     *
     * <p>Property: {@code smile.chat.speculative-max-concurrency}.
     */
    @WithDefault("0")
    int speculativeMaxConcurrency();
}
