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
package smile.serve.chat;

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
     * Enable speculative decoding with the checkpoint's own draft head: MTP for Qwen3.5/3.8, Qwen4 and GLM, DSpark for
     * MiniMax-M3.x, DeepSeek-V4.1 and Inkling-2 (ignored, with an info message, for a model or checkpoint without a draft
     * head). On by default; it is lossless up to bf16 near-tie flips. {@code false} turns it off and the draft head is not
     * loaded, which frees its memory. How many requests speculate at once is set by
     * {@link #speculativeMaxConcurrency()}; the drafts per round by {@link #speculativeTokens()}.
     *
     * <p>Property: {@code smile.chat.speculative}.
     */
    @WithDefault("true")
    boolean speculative();

    /**
     * Tokens drafted per speculative round. {@code 0} (the default) uses the model's own default: 3 for Qwen3.5/3.8 and GLM, 2
     * for Qwen4 (at most 4), the draft block of DSpark models. A positive value is capped at what the model supports (7 for
     * Qwen3.5/3.8; 4 for Qwen4; the draft block for DSpark).
     *
     * <p>Property: {@code smile.chat.speculative-tokens}.
     */
    @WithDefault("0")
    int speculativeTokens();

    /**
     * How many requests may speculate at the same time. Speculation pays for few requests; with many, the verify rows cost
     * more than they save, so each model has a measured limit and the requests beyond it decode plainly in the batched graph.
     *
     * <p>{@code 0} (the default) means <b>auto</b>: the measured limit of the loaded model, at most {@link #maxBatchSize()}:
     * <table>
     * <caption>Default limits</caption>
     * <tr><th>Model<th>Limit<th>Measured
     * <tr><td>Qwen4<td>1<td>x1.35 for one request; the batched decode graph is faster for two or more
     * <tr><td>Mistral 5<td>1<td>x1.3 to x2 for one request; a fixed speculating request costs 4 about a fifth
     * <tr><td>MiniMax-M3.x<td>4<td>DSpark drafts one request at a time (about 6 ms each)
     * <tr><td>Inkling-2<td>4 (sharded: 8)<td>x1.2 at 4 requests; the sharded graphs are captured for up to 8
     * <tr><td>DeepSeek-V4.1, GLM<td>32<td>2.1x for one request, 1.25x at 8, 1.05x at 32
     * <tr><td>Qwen3.5 / 3.8<td>{@code max-batch-size}<td>faster at every concurrency up to 48; each speculating request
     *     costs about 0.1 GB of DeltaNet checkpoint memory per GPU (lower {@code mem-fraction-static} for large batches)
     * </table>
     * A positive value overrides the limit (at most {@code max-batch-size}); {@code 1} speculates only for a lone request.
     *
     * <p>Two behaviours, chosen by the model and logged at start-up:
     * <ul>
     * <li><b>slot mode</b>: the first N requests to reach decode hold a speculation slot for their whole life (a plain step
     *     would lose their draft history); later arrivals decode plainly, and a slot goes to the next request when its holder
     *     finishes;
     * <li><b>threshold mode</b> (Qwen4, GLM, Mistral 5): at every step the requests speculate if at most N are decoding, otherwise all of
     *     them decode plainly together; a request that decoded plainly may not be able to speculate again (Qwen4: it takes
     *     one plain token per round).
     * </ul>
     *
     * <p>Property: {@code smile.chat.speculative-max-concurrency}.
     */
    @WithDefault("0")
    int speculativeMaxConcurrency();
}
