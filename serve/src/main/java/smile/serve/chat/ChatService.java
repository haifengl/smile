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

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.SubmissionPublisher;
import io.quarkus.arc.All;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.Startup;
import io.vertx.core.json.JsonObject;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import smile.decision.model.nemotron.NemotronDecision;
import smile.deep.CUDA;
import smile.llm.*;
import smile.llm.attention.AttentionBackend;
import smile.llm.attention.AttentionBackends;
import smile.llm.engine.DecodeCudaGraph;
import smile.llm.model.llama.*;
import smile.llm.model.minimax.MiniMax;
import smile.llm.model.qwen.Qwen;
import smile.onnx.genai.GenAI;
import smile.onnx.genai.GenAISupportedModels;
import smile.onnx.genai.GenAiChatModel;
import smile.serve.model.LlmModelDetails;
import smile.serve.model.ModelKind;
import smile.serve.model.ModelObject;
import smile.serve.model.OpenAiModelContributor;
import smile.util.HuggingFaceHub;
import smile.rerank.model.qwen.Qwen3Reranker;

/**
 * Application-scoped service that loads a Llama LLM and handles chat
 * completion requests.
 *
 * <p>On startup the service first checks that at least one CUDA device is
 * available. If not, it stays unavailable (HTTP 503 for chat) and does not
 * download or load model weights.
 *
 * <p>The model is loaded once at application startup from the location
 * configured by {@code smile.chat.model}:
 * <ul>
 *   <li>If the value is an existing local directory, the model is loaded
 *       directly from that path.</li>
 *   <li>Else if the value looks like a Hugging Face Hub repository ID
 *       ({@code owner/name}), the required model files are downloaded to
 *       the local HF cache before loading.</li>
 *   <li>Otherwise the chat service stays unavailable (no HF download is
 *       attempted for filesystem-like paths).</li>
 * </ul>
 *
 * <p>If the model cannot be loaded, the service starts in an
 * <em>unavailable</em> state and every chat request returns HTTP 503.
 *
 * @author Haifeng Li
 */
@Startup
@ApplicationScoped
public class ChatService implements OpenAiModelContributor {
    private static final Logger logger = Logger.getLogger(ChatService.class);

    /** The loaded LLM; {@code null} when the model failed to load. */
    private volatile LanguageModel model;
    /** Request-oriented runtime; {@code null} when no model is loaded. */
    private volatile smile.llm.engine.InferenceEngine engine;
    /** Process-wide tok/s across all in-flight chat generations. */
    private final AggregateTokenThroughput aggregateThroughput = new AggregateTokenThroughput();
    /**
     * Public model id exposed by the chat API (HF repo id or local directory
     * name). Independent of family-prefixed {@code toString()} labels.
     */
    private volatile String modelId = "unknown";
    /** Sampling parameters for requests that set none; resolved when a model is loaded. */
    private volatile SamplingDefaults sampling = SamplingDefaults.FALLBACK;
    /** OpenAI {@code owned_by} value for the loaded model. */
    private volatile String ownedBy = ModelObject.UNKNOWN_OWNER;
    /** Unix epoch seconds when the model finished loading. */
    private volatile long createdAt;
    /** {@code "huggingface"} or {@code "local"} when a model is loaded. */
    private volatile String source;
    /** Telemetry plugins for LLM serving. */
    private final List<LlmMetrics> llmMetrics;
    /** Native MTP speculation (from {@code smile.chat.speculative}). */
    private volatile boolean speculative;
    /** Draft depth override ({@code 0} = model default). */
    private volatile int speculativeTokens;
    /** Injected configuration objects. */
    private final ChatServiceConfig config;
    private final KvCacheConfig kvCache;
    private final OgaChatConfig oga;
    /** JVM shutdown hook ensuring clean cleanup of native resources on exit. */
    private final Thread shutdownHook = new Thread(this::shutdown, "chat-service-shutdown");

    /**
     * Loads the LLM upon application start.
     * The {@code @ApplicationScoped} scope ensures the model is loaded once and reused.
     *
     * <p>After weights (and Qwen DeltaNet state) are loaded, a shared
     * {@link smile.llm.cache.KvCachePool} is sized with SGLang
     * {@code mem-fraction-static} semantics via
     * {@link ChatServiceConfig#memFractionStatic()}: {@code y × total} for the
     * static region, with KV getting the remainder inside that budget. The pool
     * element dtype comes from {@link KvCacheConfig#dtype()} when set, otherwise
     * from the model's {@code config.json} {@code torch_dtype}.
     *
     * @param config  the chat service configuration.
     * @param kvCache KV-cache storage configuration.
     */
    @Inject
    public ChatService(ChatServiceConfig config, KvCacheConfig kvCache,
                       OgaChatConfig oga, @All List<LlmMetrics> llmMetrics) {
        this.config = config;
        this.kvCache = kvCache;
        this.oga = oga;
        this.llmMetrics = llmMetrics == null ? List.of() : List.copyOf(llmMetrics);
        this.speculative = config.speculative();
        this.speculativeTokens = config.speculativeTokens();
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM already shutting down
        }
        Optional<String> maybeModel = config.model().filter(s -> !s.isBlank());
        if (maybeModel.isEmpty()) {
            logger.info("No chat model configured (smile.chat.model is not set); chat completions will return HTTP 503");
            this.modelId = "unknown";
            return;
        }
        String modelSpec = maybeModel.get();
        try {
            loadInternal(modelSpec, config, kvCache);
        } catch (Exception ex) {
            // Keep the service up in an unavailable state so classic ML / ONNX
            // endpoints still work; chat requests return HTTP 503.
            logger.warnf(ex, "Failed to load chat model '%s'; chat completions will return HTTP 503",
                    modelSpec);
            model = null;
            engine = null;
            modelId = "unknown";
        }
    }

    private void loadInternal(String modelSpec, ChatServiceConfig effConfig, KvCacheConfig effKvCache) throws Exception {
        this.modelId = resolveServedModelName(modelSpec, effConfig);
        this.speculative = effConfig.speculative();
        this.speculativeTokens = effConfig.speculativeTokens();

        long cudaDevices = CUDA.isAvailable() ? CUDA.deviceCount() : 0L;
        Path localPath = Path.of(modelSpec);
        boolean localDir = Files.isDirectory(localPath);
        boolean preferTorch = cudaDevices >= 1L
                && ((localDir && isBuiltinTorchCheckpoint(localPath))
                || (!localDir && looksLikeHuggingFaceRepoId(modelSpec)
                && isBuiltinTorchFamily(modelSpec)));

        // A Whisper directory has a tokenizer.json, which would pass for a Llama checkpoint.
        if (localDir && isSpeechCheckpoint(localPath)) {
            throw new BadRequestException("'" + modelSpec + "' is a speech-to-text model; set smile.asr.model instead");
        }
        if (localDir && isEmbeddingCheckpoint(localPath)) {
            throw new BadRequestException("'" + modelSpec + "' is an embedding model; set smile.embedding.model instead");
        }

        if (localDir && NemotronDecision.isCheckpoint(localPath)) {
            // Its config.json and tokenizer.json would pass for a Llama checkpoint.
            throw new BadRequestException("'" + modelSpec + "' is a decision model; set smile.decision.model instead");
        }

        if (localDir && Qwen3Reranker.isCheckpoint(localPath)) {
            // Its config.json is that of a Qwen3 chat model.
            throw new BadRequestException("'" + modelSpec + "' is a reranker; set smile.rerank.model instead");
        }

        if (preferTorch) {
            logger.infof("CUDA devices detected: %d; loading builtin Torch chat model '%s'",
                    cudaDevices, modelSpec);
            loadTorchModel(effConfig, effKvCache, modelSpec, localPath, localDir);
        } else if (oga.enabled()) {
            if (cudaDevices < 1L) {
                logger.infof("No CUDA (or non-builtin architecture); trying OGA fallback for '%s'",
                        modelSpec);
            } else {
                logger.infof("Non-builtin architecture with CUDA; trying OGA fallback for '%s'",
                        modelSpec);
            }
            loadOgaModel(modelSpec, oga, effConfig.modelLoaderThreads());
        } else {
            logger.warnf("Chat model '%s' not loaded (oga disabled and Torch path not selected)",
                    modelSpec);
            throw new BadRequestException("Cannot load model '" + modelSpec + "': no suitable Torch/CUDA or ONNX Runtime GenAI provider available");
        }

        // After the load, so a Hugging Face repo id has been downloaded into the cache.
        SamplingDefaults resolved = SamplingDefaults.resolve(
                SamplingDefaults.checkpointDir(modelSpec).orElse(null), effConfig.temperature(), effConfig.topP());
        this.sampling = resolved;
        logger.infof("Sampling defaults for requests that set none: temperature=%s, top_p=%s (%s)",
                resolved.temperature(), resolved.topP(), resolved.source());
    }

    /** The request's temperature, or the server default when it sets none. */
    private double temperature(CompletionRequest request) {
        return request.temperature != null ? request.temperature : sampling.temperature();
    }

    /** The request's top-p, or the server default when it sets none. */
    private double topP(CompletionRequest request) {
        return request.topP != null ? request.topP : sampling.topP();
    }

    /**
     * Dynamically loads a chat model with optional serving configuration overrides.
     * If a model with the same ID is already loaded, fails with 409 Conflict.
     *
     * @param modelSpec model repository ID or local path.
     * @param overrides optional JSON configuration overrides.
     * @return model loading details.
     * @throws ClientErrorException if model with same ID is already loaded.
     * @throws BadRequestException if loading fails.
     */
    public synchronized Map<String, Object> load(String modelSpec, JsonObject overrides) throws ClientErrorException, BadRequestException {
        if (modelSpec == null || modelSpec.isBlank()) {
            throw new BadRequestException("Model spec must not be blank");
        }
        ChatServiceConfig effConfig = DynamicChatConfig.overlay(config, modelSpec, overrides);
        KvCacheConfig effKvCache = DynamicChatConfig.overlay(kvCache, overrides);

        String targetModelId = resolveServedModelName(modelSpec, effConfig);
        if (isAvailable() && targetModelId.equals(modelId)) {
            throw new ClientErrorException(
                    "Chat model '" + modelId + "' is already loaded. Use POST /v1/models/load with a different model, or unload it first.",
                    Response.Status.CONFLICT);
        }

        if (isAvailable()) {
            logger.infof("Unloading currently active chat model '%s' before loading '%s'", modelId, targetModelId);
            shutdown();
        }

        try {
            loadInternal(modelSpec, effConfig, effKvCache);
            if (model == null) {
                throw new BadRequestException("Model '" + modelSpec + "' could not be loaded: no valid checkpoint or GenAI model found");
            }
        } catch (Exception ex) {
            logger.errorf(ex, "Failed to dynamically load chat model '%s'", modelSpec);
            shutdown();
            modelId = "unknown";
            if (ex instanceof ClientErrorException cee) {
                throw cee;
            }
            if (ex instanceof BadRequestException bre) {
                throw bre;
            }
            throw new BadRequestException("Failed to load chat model '" + modelSpec + "': " + ex.getMessage(), ex);
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("status", "loaded");
        details.put("id", modelId);
        details.put("kind", ModelKind.LLM.name());
        if (model != null && model.family() != null && !model.family().isBlank()) {
            details.put("family", model.family());
        }
        details.put("model", modelSpec);
        details.put("source", source);
        details.put("devices", effConfig.devices());
        details.put("max_batch_size", effConfig.maxBatchSize());
        details.put("max_seq_len", model != null ? model.maxSeqLen() : effConfig.maxSeqLen());
        return details;
    }

    /**
     * Unloads the active chat model, freeing GPU and native resources.
     *
     * @param timeout grace duration.
     * @return {@code true} when unloaded.
     */
    public synchronized boolean unload(Duration timeout) {
        if (!isAvailable()) {
            return true;
        }
        logger.infof("Unloading chat model '%s'", modelId);
        shutdown();
        modelId = "unknown";
        return true;
    }

    private void loadTorchModel(ChatServiceConfig config, KvCacheConfig kvCache,
                                String modelSpec, Path localPath, boolean localDir)
            throws Exception {
        AttentionBackend requested = AttentionBackend.parse(config.attentionBackend());
        AttentionBackends.install(requested);
        if (requested == AttentionBackend.FLASHINFER
                && AttentionBackends.current() != AttentionBackend.FLASHINFER
                && !config.flashinferAllowTorchFallback()) {
            throw new IllegalStateException(
                    "FlashInfer requested but unavailable and flashinfer-allow-torch-fallback=false");
        }
        logger.infof("Decode CUDA graph: %s",
                DecodeCudaGraph.enabled() ? "enabled" : "disabled");
        double memFraction = config.memFractionStatic();
        String rawKvDtype = kvCache.dtype();
        String kvDtype = (rawKvDtype == null || rawKvDtype.isBlank() || "auto".equalsIgnoreCase(rawKvDtype.trim()))
                ? null
                : rawKvDtype.trim();
        int pageSize = kvCache.pageSize();
        if (localDir) {
            model = loadFromLocal(localPath, config, memFraction, kvDtype, pageSize);
            ownedBy = ModelObject.ownedByFromFamily(model.family());
            source = "local";
            createdAt = Instant.now().getEpochSecond();
        } else if (looksLikeHuggingFaceRepoId(modelSpec)) {
            model = loadFromHuggingFace(config, modelSpec, memFraction, kvDtype, pageSize);
            ownedBy = ModelObject.ownedByFromHuggingFaceId(modelSpec);
            source = "huggingface";
            createdAt = Instant.now().getEpochSecond();
        } else {
            logger.warnf("Chat model '%s' is neither a local directory nor a Hugging Face "
                    + "repository ID; chat completions will return HTTP 503", modelSpec);
        }
        finishModelSetup(config, kvCache);
    }

    private void loadOgaModel(String modelSpec, OgaChatConfig oga, int modelLoaderThreads) throws Exception {
        // Serve never runs Olive at startup (conversion can take hours). Open only
        // GenAI-ready trees: HF/local (incl. nested packages) or a prior Olive cache.
        Path genAiDir = GenAiModelPaths.resolveGenAiReady(modelSpec, modelLoaderThreads)
                .or(() -> Olive.resolveCached(modelSpec, oga))
                .orElse(null);
        if (genAiDir == null) {
            if (looksLikeHuggingFaceRepoId(modelSpec)
                    && !GenAiModelPaths.listHfGenAiConfigPaths(modelSpec).isEmpty()) {
                logger.warnf("Model '%s' publishes nested GenAI packages but none could be "
                        + "materialized for the current EP; chat completions will return HTTP 503",
                        modelSpec);
            } else {
                logger.warnf("Model '%s' is not GenAI-ready (no genai_config.json / Olive cache). "
                        + "Convert offline with Olive (see smile.serve.chat.Olive) or point "
                        + "smile.chat.model at a GenAI package; chat completions will return HTTP 503",
                        modelSpec);
            }
            return;
        }
        source = looksLikeHuggingFaceRepoId(modelSpec) ? "huggingface" : "local";
        model = GenAiChatModel.open(genAiDir);
        ownedBy = ModelObject.ownedByFromFamily(model.family());
        createdAt = Instant.now().getEpochSecond();
        logger.infof("Loaded GenAI chat model '%s' (continuous batching unavailable)",
                modelId);
        // No InferenceEngine for GenAI — serial LanguageModel.generate path.
        finishModelSetupForGenAi();
    }

    private void finishModelSetup(ChatServiceConfig config, KvCacheConfig kvCache) {
        if (model == null) {
            return;
        }
        applyPrefixReuse(model, kvCache.prefixReuse(), kvCache.hybridPrefixReplay());
        applySpeculative(model, config.speculative(), config.speculativeTokens());
        if (model instanceof MiniMax minimax) {
            // Requests are only flagged speculative when a draft is loaded (a flagged request leaves the batched decode
            // path), and ask for the model's own draft count unless the config sets one.
            this.speculative = config.speculative() && minimax.isSpeculativeEnabled();
            if (config.speculativeTokens() <= 0) {
                this.speculativeTokens = minimax.numSpeculativeTokens();
            }
        } else if (model instanceof Qwen qwen) {
            // As for the models below: a checkpoint without MTP weights (such as MiniCPM-OCR) must not flag its requests,
            // which would then decode one at a time.
            this.speculative = config.speculative() && qwen.isSpeculativeEnabled();
        } else if (model instanceof smile.llm.model.llama.Llama) {
            this.speculative = false;
        } else if (model instanceof smile.llm.model.mistral.Mistral5 mistral) {
            // a request is only flagged speculative when the predictor is loaded: a flagged request leaves the batched
            // decode path
            this.speculative = config.speculative() && mistral.hasDrafter();
            if (this.speculative) {
                this.speculativeTokens = config.speculativeTokens() > 0 ? Math.min(config.speculativeTokens(), 3) : 3;
                logger.infof("MTP speculative decoding enabled for Mistral 5 (drafts=%d)", this.speculativeTokens);
            }
        } else if (model instanceof smile.llm.model.deepseek.DeepSeek deepseek) {
            // DSpark draft head (mtp.* tensors): requests are only flagged speculative when it is loaded, because a flagged
            // request without a draft would leave the batched decode path and run one plain step at a time.
            this.speculative = config.speculative() && deepseek.hasDraft();
            if (this.speculative) {
                this.speculativeTokens = config.speculativeTokens() > 0
                        ? Math.min(config.speculativeTokens(), deepseek.draftBlock()) : deepseek.draftBlock();
                logger.infof("DSpark speculative decoding enabled for DeepSeek (drafts=%d)", this.speculativeTokens);
            } else if (config.speculative()) {
                logger.infof("Speculative decoding is on but this DeepSeek checkpoint has no DSpark draft head; "
                        + "using plain decoding");
            }
        } else if (model instanceof smile.llm.model.inkling.Inkling inkling) {
            // DSpark draft (mtp.safetensors): requests are only flagged speculative when it is loaded and the fused verify
            // graphs are available, because a flagged request without them would run one row at a time
            this.speculative = config.speculative() && inkling.hasDraft();
            if (this.speculative) {
                this.speculativeTokens = config.speculativeTokens() > 0
                        ? Math.min(config.speculativeTokens(), inkling.draftBlock()) : inkling.draftBlock();
                logger.infof("DSpark speculative decoding enabled for Inkling (drafts=%d)", this.speculativeTokens);
            }
        } else if (model instanceof smile.llm.model.inkling.InklingTp tp) {
            // DSpark draft (replicated on every rank): requests are only flagged speculative when it and the verify graphs
            // are loaded, because a flagged request without them would run one row at a time
            this.speculative = config.speculative() && tp.hasDraft();
            if (this.speculative) {
                this.speculativeTokens = config.speculativeTokens() > 0
                        ? Math.min(config.speculativeTokens(), tp.draftBlock()) : tp.draftBlock();
                logger.infof("DSpark speculative decoding enabled for sharded Inkling (drafts=%d)", this.speculativeTokens);
            }
        } else if (model instanceof smile.llm.model.qwen4.Qwen4 qwen4) {
            // The checkpoint's multi-token predictor: requests are only flagged speculative when it is loaded, because a flagged
            // request leaves the batched decode graph. One speculating request is faster than the batch (x1.35 for one request),
            // two or more are not, so only one request holds the speculation slot (see defaultSpeculators below).
            this.speculative = config.speculative() && qwen4.hasPredictor();
            if (this.speculative) {
                this.speculativeTokens = config.speculativeTokens() > 0 ? Math.min(config.speculativeTokens(), 4) : 2;
                logger.infof("MTP speculative decoding enabled for Qwen4 (drafts=%d)", this.speculativeTokens);
            }
        } else if (model instanceof smile.llm.model.glm.Glm glm) {
            // The MTP layer is loaded unless smile.chat.speculative=false (or SMILE_GLM_MTP=0 / -Dsmile.glm.speculative=false).
            this.speculative = config.speculative() && glm.hasMtp();
            if (this.speculative) {
                this.speculativeTokens = config.speculativeTokens() > 0 ? config.speculativeTokens() : 3;
                logger.infof("MTP speculative decoding enabled for GLM (drafts=%d)", this.speculativeTokens);
            }
            glm.warmGraphs(this.speculative ? this.speculativeTokens : 0);
        }
        logQuantBackend(model, config, kvCache);
        if (model instanceof smile.llm.engine.ModelExecutor exec) {
            int maxInFlight = Math.max(1, config.maxBatchSize());
            int maxDecode = config.maxDecodeBatch() > 0
                    ? config.maxDecodeBatch() : maxInFlight;
            // a sharded Inkling prefill chunk costs ~0.4 s of overhead whatever its size: a larger budget is faster
            int prefillBudget = Math.max(1, config.prefillTokenBudget());
            if (model instanceof smile.llm.model.inkling.InklingTp) {
                prefillBudget = Math.max(prefillBudget, 4096);
            }
            engine = new smile.llm.engine.InferenceEngine(
                    exec,
                    maxInFlight,
                    maxDecode,
                    prefillBudget,
                    config.admissionTimeoutMs(),
                    Math.max(0L, config.admitCoalesceMs()));
            // smile.chat.speculative-max-concurrency: 0 = the default measured for this model (see defaultSpeculators); a positive
            // value overrides it, at most the batch size.
            int configured = config.speculativeMaxConcurrency();
            int speculators = configured > 0
                    ? Math.min(configured, Math.max(1, config.maxBatchSize()))
                    : defaultSpeculators(model, config.maxBatchSize());
            engine.setMaxSpeculativeConcurrency(speculators);
            if (this.speculative) {
                logger.infof("Speculation: model=%s drafts=%d %s up to %d request(s) (%s)", modelId, this.speculativeTokens,
                        exec.speculationSwitchable()
                                ? "threshold mode: speculates while at most that many requests decode, otherwise every request decodes plainly,"
                                : "slot mode: the first requests hold a slot and speculate for their whole life, later ones decode plainly,",
                        speculators, configured > 0 ? "smile.chat.speculative-max-concurrency" : "model default");
            } else {
                logger.infof("Speculation: off for model=%s (smile.chat.speculative=%s)", modelId, config.speculative());
            }
            String sysProp = System.getProperty("smile.chat.max-batch-size");
            logger.infof("Chat continuous batching: model=%s family=%s maxSeqLen=%d "
                            + "maxInFlight=%d maxDecodeBatch=%d prefillTokenBudget=%d "
                            + "admissionTimeoutMs=%d admitCoalesceMs=%d speculativeMaxConcurrency=%d "
                            + "(config.maxBatchSize=%d, -Dsmile.chat.max-batch-size=%s)",
                    modelId, model.family(), model.maxSeqLen(),
                    engine.maxInFlight(), engine.maxDecodeBatch(),
                    prefillBudget,
                    config.admissionTimeoutMs(),
                    engine.admitCoalesceMs(),
                    engine.maxSpeculativeConcurrency(),
                    config.maxBatchSize(),
                    sysProp == null ? "<unset>" : sysProp);
            if (engine.maxInFlight() <= 1) {
                logger.warnf("maxInFlight=1 — parallel requests run one at a time. "
                                + "Raise smile.chat.max-batch-size (e.g. JAVA_OPTS_APPEND "
                                + "-Dsmile.chat.max-batch-size=4 in Docker).");
            }
        } else {
            logger.warnf("Chat model %s does not implement ModelExecutor; "
                    + "continuous batching unavailable", modelId);
        }
        llmMetrics.forEach(m -> m.bind(modelId, engine));
    }

    private void finishModelSetupForGenAi() {
        // GenAI: no prefix reuse / speculative / InferenceEngine.
        llmMetrics.forEach(m -> m.bind(modelId, null));
    }

    /**
     * Returns {@code true} when the local checkpoint is a smile.llm.model
     * Llama or Qwen layout suitable for the Torch path.
     */
    static boolean isBuiltinTorchCheckpoint(Path checkpointDir) throws IOException {
        if (checkpointDir == null || !Files.isDirectory(checkpointDir)) {
            return false;
        }
        if (isMistral5Checkpoint(checkpointDir)) {
            return true;
        }
        if (isQwenCheckpoint(checkpointDir) || isOcrCheckpoint(checkpointDir) || isMiniMaxCheckpoint(checkpointDir) || isDeepSeekCheckpoint(checkpointDir)
                || isGlmCheckpoint(checkpointDir) || isInklingCheckpoint(checkpointDir) || isQwen4Checkpoint(checkpointDir)) {
            return true;
        }
        // Llama-family: HF config.json model_type llama, or classic tokenizer layout.
        Path config = checkpointDir.resolve("config.json");
        if (Files.isRegularFile(config)) {
            String json = Files.readString(config);
            if (json.contains("\"model_type\"") && json.toLowerCase().contains("llama")) {
                return true;
            }
        }
        return Files.isRegularFile(checkpointDir.resolve("tokenizer.model"))
                || Files.isRegularFile(checkpointDir.resolve("original").resolve("tokenizer.model"))
                || Files.isRegularFile(checkpointDir.resolve("tokenizer.json"));
    }

    /**
     * Returns {@code true} for a Mistral 5 checkpoint in Mistral's own layout: {@code params.json} with a
     * {@code hybrid_layer_pattern} (there is no {@code config.json}).
     */
    static boolean isMistral5Checkpoint(Path checkpointDir) throws IOException {
        Path params = checkpointDir.resolve("params.json");
        return Files.isRegularFile(params)
                && new tools.jackson.databind.ObjectMapper().readTree(params.toFile()).has("hybrid_layer_pattern");
    }

    /** Returns {@code true} when {@code config.json} identifies a MiniCPM-OCR checkpoint. */
    static boolean isOcrCheckpoint(Path checkpointDir) throws IOException {
        return "minicpm_ocr".equals(modelType(checkpointDir));
    }

    /** Returns {@code true} when {@code config.json} identifies a Whisper checkpoint. */
    static boolean isSpeechCheckpoint(Path checkpointDir) throws IOException {
        return "whisper".equals(modelType(checkpointDir));
    }

    /** Returns {@code true} when {@code config.json} identifies an EmbeddingGemma 2 checkpoint. */
    static boolean isEmbeddingCheckpoint(Path checkpointDir) throws IOException {
        return "embedding_gemma2".equals(modelType(checkpointDir));
    }

    /** The {@code model_type} of {@code config.json}, empty if there is none. */
    private static String modelType(Path checkpointDir) throws IOException {
        Path config = checkpointDir.resolve("config.json");
        return Files.isRegularFile(config)
                ? new tools.jackson.databind.ObjectMapper().readTree(config.toFile()).path("model_type").asString("")
                : "";
    }

    /**
     * Returns {@code true} when the HF id looks like a builtin Torch Llama/Qwen family.
     */
    static boolean isBuiltinTorchFamily(String modelSpec) {
        if (isMiniMaxRepoId(modelSpec) || isDeepSeekRepoId(modelSpec) || isGlmRepoId(modelSpec) || isInklingRepoId(modelSpec)
                || isQwen4RepoId(modelSpec)) {
            return true;
        }
        return GenAISupportedModels.matchRepoId(modelSpec)
                .map(f -> f == GenAISupportedModels.Family.LLAMA
                        || f == GenAISupportedModels.Family.QWEN)
                .orElse(false);
    }

    void onStop(@Observes ShutdownEvent event) {
        shutdown();
    }

    @PreDestroy
    synchronized void shutdown() {
        try {
            Runtime.getRuntime().removeShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM is in process of shutting down
        }
        if (engine != null) {
            try {
                engine.close();
            } catch (Exception e) {
                logger.warnf(e, "Failed to close inference engine");
            }
            engine = null;
        }
        if (model instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                logger.warnf(e, "Failed to close chat model");
            }
        }
        model = null;
        llmMetrics.forEach(LlmMetrics::unbind);

        try {
            GenAI.shutdown();
        } catch (Throwable t) {
            logger.debugf(t, "GenAI shutdown failed");
        }
    }

    /**
     * Applies {@code smile.chat.kv-cache.prefix-reuse} (and hybrid replay) to
     * the loaded chat model.
     */
    static void applyPrefixReuse(LanguageModel model, boolean enabled) {
        applyPrefixReuse(model, enabled, true);
    }

    /**
     * @param enabled            radix KV prefix reuse.
     * @param hybridPrefixReplay when {@code true}, hybrid Qwen restores DeltaNet
     *                           via warm-prefix replay so reuse is safe.
     */
    static void applyPrefixReuse(LanguageModel model, boolean enabled,
                                 boolean hybridPrefixReplay) {
        switch (model) {
            case Llama llama -> llama.setPrefixReuseEnabled(enabled);
            case MiniMax minimax -> minimax.setPrefixReuseEnabled(enabled);
            case smile.llm.model.mistral.Mistral5 mistral -> mistral.setPrefixReuseEnabled(enabled);
            case smile.llm.model.deepseek.DeepSeek deepseek -> deepseek.setPrefixReuseEnabled(enabled);
            case smile.llm.model.inkling.Inkling inkling -> inkling.setPrefixReuseEnabled(enabled);
            case smile.llm.model.inkling.InklingTp tp -> tp.setPrefixReuseEnabled(enabled);
            case Qwen qwen -> {
                qwen.setPrefixReplayEnabled(hybridPrefixReplay);
                qwen.setPrefixReuseEnabled(enabled);
            }
            default -> { }
        }
    }

    /**
     * Whether the text of a streamed reply starts with reasoning that ends at a {@code </think>} (the prompt left the reasoning
     * block open), so that the stream must split reasoning from the answer.
     *
     * @param request the request.
     * @return {@code true} when the model generates reasoning first.
     */
    boolean streamsReasoningFirst(CompletionRequest request) {
        LanguageModel m = model;
        if (m == null) {
            return false;
        }
        try {
            return m.promptOpensReasoning(request.toChatOptions());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Whether a streamed reply may open its reasoning block itself (see {@link LanguageModel#repliesMayOpenReasoning}).
     *
     * @return {@code true} to separate reasoning when the reply starts with {@code <think>}.
     */
    boolean repliesMayOpenReasoning() {
        LanguageModel m = model;
        return m != null && m.repliesMayOpenReasoning();
    }

    /**
     * The speculation limit used when {@code smile.chat.speculative-max-concurrency} is 0: the number each model was measured
     * to gain from (more speculating requests than this are slower than batched plain decoding).
     *
     * @param model        the loaded model.
     * @param maxBatchSize the configured batch size.
     * @return the number of requests that may speculate at once.
     */
    static int defaultSpeculators(Object model, int maxBatchSize) {
        int batch = Math.max(1, maxBatchSize);
        if (model instanceof MiniMax) {
            return Math.min(4, batch);          // DSpark drafts one request at a time (~6 ms each): stops paying beyond ~4 (Flash, TP8)
        } else if (model instanceof smile.llm.model.deepseek.DeepSeek) {
            return Math.min(32, batch);         // 2.1x for one request, 1.5x at 4, 1.25x at 8, 1.14x at 16, 1.05x at 32 (8 x A100)
        } else if (model instanceof smile.llm.model.inkling.Inkling) {
            return Math.min(4, batch);          // one A100: x1.5 (chat, code) / x1.14 (prose) for one request, x1.2 / x0.93 at 4; a cap below the batch size leaves a mixed cohort that is slower than either mode
        } else if (model instanceof smile.llm.model.inkling.InklingTp) {
            return Math.min(8, batch);          // verify + draft graphs are captured for up to 8 requests per round
        } else if (model instanceof smile.llm.model.mistral.Mistral5) {
            return 1;                           // one request drafts; the batched decode graph is faster for two or more
        } else if (model instanceof smile.llm.model.qwen4.Qwen4) {
            return 1;                           // x1.35 for one request; the batched decode graph is faster for two or more
        } else if (model instanceof smile.llm.model.glm.Glm) {
            return Math.min(32, batch);         // batched verify windows pay up to 32 (+1.25x at 8, 1.2x at 16, 1.07x at 32 aggregate)
        }
        return batch;                           // Qwen3.5 / 3.8: batched MTP measured faster at every concurrency up to 48
    }

    /**
     * Rows of DeltaNet checkpoint memory to reserve at load for batched MTP speculation (0 when off).
     */
    static int speculativeRows(ChatServiceConfig config) {
        if (!config.speculative()) {
            return 0;
        }
        int limit = config.speculativeMaxConcurrency();
        return limit > 0 ? Math.min(limit, config.maxBatchSize()) : config.maxBatchSize();
    }

    /**
     * Applies speculative decoding knobs to Qwen (MTP) or MiniMax (DSpark) when present.
     */
    static void applySpeculative(LanguageModel model, boolean enabled, int numTokens) {
        if (model instanceof MiniMax minimax) {
            minimax.setNumSpeculativeTokens(numTokens);
            minimax.setSpeculativeEnabled(enabled);
            if (enabled && minimax.isSpeculativeEnabled()) {
                logger.infof("DSpark speculative decoding enabled (drafts=%d)", minimax.numSpeculativeTokens());
            } else if (enabled) {
                logger.infof("Speculative decoding is on but this MiniMax checkpoint has no DSpark draft "
                        + "(or it is disabled); using plain decoding");
            }
            return;
        }
        if (model instanceof Qwen qwen) {
            qwen.setNumSpeculativeTokens(numTokens);
            qwen.setSpeculativeEnabled(enabled);
            if (enabled && qwen.isSpeculativeEnabled()) {
                logger.infof("MTP speculative decoding enabled (drafts=%d)",
                        qwen.numSpeculativeTokens());
            } else if (enabled) {
                logger.infof("MTP speculative decoding is on but this checkpoint has no MTP weights; "
                        + "using plain decoding");
            }
        }
    }

    /**
     * Logs checkpoint quant format vs selected weight GEMM backend (primary vs failover).
     */
    static void logQuantBackend(LanguageModel model, ChatServiceConfig config, KvCacheConfig kvCache) {
        if (model instanceof MiniMax minimax) {
            logger.infof("Weight quant: MiniMax-M3 weight mode %s", minimax.weightMode());
            return;
        }
        if (model instanceof smile.llm.model.inkling.Inkling) {
            logger.infof("Weight quant: Inkling-2 experts NVFP4 (layers 0-19) and MXFP8 (layers 20-23) on Marlin, attention bf16");
            return;
        }
        if (model instanceof smile.llm.model.inkling.InklingTp) {
            logger.infof("Weight quant: Inkling-2-Small experts NVFP4 (layers 0-39) and MXFP8 (layers 40-47) on Marlin, attention bf16");
            return;
        }
        try {
            String modelPath = config.model().orElse(null);
            if (modelPath == null || modelPath.isBlank()) {
                return;
            }
            Path dir = Path.of(modelPath);
            if (!Files.isDirectory(dir) && looksLikeHuggingFaceRepoId(modelPath)) {
                dir = HuggingFaceHub.tryLoadFromCache(modelPath, "config.json")
                        .map(Path::getParent)
                        .orElse(dir);
            }
            if (!Files.isDirectory(dir)) {
                logger.infof("Weight quant: backend config=%s (checkpoint path not local; "
                                + "format detection at load)",
                        config.quantization());
                return;
            }
            var format = smile.llm.quant.QuantFormatDetector.detect(dir);
            int deviceId = parallelConfig(config).devices()[0];
            smile.deep.tensor.Device device = smile.deep.tensor.Device.CUDA((byte) deviceId);
            String override = config.quantization() == null ? "auto" : config.quantization().trim();
            smile.llm.quant.WeightGemmBackend backend;
            if ("auto".equalsIgnoreCase(override) || override.isEmpty()) {
                backend = smile.llm.quant.WeightGemmBackend.select(device, format);
            } else {
                backend = smile.llm.quant.WeightGemmBackend.valueOf(override.toUpperCase());
            }
            int[] cc = smile.llm.quant.WeightGemmBackend.computeCapability(device);
            logger.infof("Weight quant: format=%s backend=%s (%s) sm_%d%d kvDtype=%s",
                    format, backend,
                    backend.isFailover() ? "failover" : (backend.isPrimary() ? "primary" : "dense"),
                    cc[0], cc[1],
                    kvCache.dtype());
        } catch (Exception e) {
            logger.warnf(e, "Weight quant backend probe failed (model still usable if dense)");
        }
    }

    /**
     * Resolves the public API model name from an explicit {@code smile.chat.served-model-name}
     * override when configured, otherwise falling back to {@link #publicModelId(String)}.
     *
     * @param modelSpec the configured {@code smile.chat.model} value.
     * @param config    effective chat service configuration.
     * @return the served model name.
     */
    static String resolveServedModelName(String modelSpec, ChatServiceConfig config) {
        if (config != null) {
            Optional<String> override = config.servedModelName()
                    .map(String::trim)
                    .filter(s -> !s.isBlank());
            if (override.isPresent()) {
                return override.get();
            }
        }
        return publicModelId(modelSpec);
    }

    /**
     * Derives the public API model id from {@code smile.chat.model}.
     *
     * <ul>
     *   <li>Local directory → final path segment (e.g. {@code Llama3.1-8B-Instruct})</li>
     *   <li>Hugging Face repo id → as configured (e.g. {@code Qwen/Qwen2.5-7B-Instruct})</li>
     * </ul>
     *
     * @param modelSpec the configured {@code smile.chat.model} value.
     * @return the public model id.
     */
    static String publicModelId(String modelSpec) {
        if (modelSpec == null || modelSpec.isBlank()) {
            return "unknown";
        }
        String spec = modelSpec.trim();
        // Prefer Hub repo ids over Files.isDirectory — a relative path such as
        // "meta-llama/Llama-3.1-8B-Instruct" may accidentally exist on disk.
        if (looksLikeHuggingFaceRepoId(spec)) {
            return spec;
        }
        Path path = Path.of(spec);
        if (Files.isDirectory(path)) {
            Path fileName = path.getFileName();
            return fileName != null ? fileName.toString() : spec;
        }
        return spec;
    }

    /**
     * Returns {@code true} when {@code spec} looks like a Hugging Face Hub
     * repository ID ({@code owner/name}), not a filesystem path.
     *
     * <p>Rejects absolute paths, relative path prefixes ({@code ./}, {@code ../}),
     * Windows drive letters, and multi-segment paths such as
     * {@code serve/src/test/resources/...}.
     *
     * @param spec the configured {@code smile.chat.model} value.
     * @return {@code true} if the value should be resolved via Hugging Face Hub.
     */
    public static boolean looksLikeHuggingFaceRepoId(String spec) {
        return smile.serve.model.ModelSpecs.looksLikeHuggingFaceRepoId(spec);
    }

    /**
     * Returns {@code true} if the LLM model is loaded and ready.
     *
     * @return {@code true} if available.
     */
    public boolean isAvailable() {
        return model != null;
    }

    /**
     * Returns the public model id used in chat completion requests/responses.
     *
     * <p>This is the configured Hugging Face repo id or local directory name —
     * not a Meta/Llama-specific prefix — so future non-Llama models keep a
     * stable client-facing id.
     *
     * @return the model id, or {@code "unknown"} when the model is not loaded.
     */
    public String modelName() {
        return model != null ? modelId : "unknown";
    }

    /**
     * Returns OpenAI-shaped descriptors for currently loaded chat models.
     *
     * @return a singleton list when a model is loaded; otherwise empty.
     */
    @Override
    public List<ModelObject> listOpenAiModels() {
        return findOpenAiModel(modelId, false).map(List::of).orElseGet(List::of);
    }

    /**
     * Looks up the loaded chat model as an OpenAI {@link ModelObject}.
     *
     * @param id       the requested model id.
     * @param detailed when {@code true}, include {@link LlmModelDetails}.
     * @return the model object when loaded and ids match; otherwise empty.
     */
    @Override
    public Optional<ModelObject> findOpenAiModel(String id, boolean detailed) {
        if (model == null || id == null || id.isBlank()) {
            return Optional.empty();
        }
        if (!modelId.equals(id.trim())) {
            return Optional.empty();
        }
        LlmModelDetails llm = detailed ? LlmModelDetails.of(model, source) : null;
        return Optional.of(ModelObject.of(modelId, createdAt, ownedBy, ModelKind.LLM,
                model.family(), null, null, llm));
    }

    /**
     * Looks up the loaded chat model as a lean OpenAI {@link ModelObject}.
     *
     * @param id the requested model id.
     * @return the model object when loaded and ids match; otherwise empty.
     */
    public Optional<ModelObject> findOpenAiModel(String id) {
        return findOpenAiModel(id, false);
    }

    /**
     * Returns {@code true} when {@code requested} may be served by the loaded model.
     *
     * <p>{@code null}, blank, or omitted requests are accepted and use the loaded
     * model. Otherwise the value must equal {@link #modelName()}.
     *
     * @param requested the {@code model} field from the chat completion request.
     * @return {@code true} if the request may proceed.
     */
    public boolean acceptsModel(String requested) {
        return matchesModelId(requested, modelName());
    }

    /**
     * Pure matching helper for {@link #acceptsModel(String)}.
     *
     * @param requested    request {@code model} value.
     * @param loadedModelId currently loaded model id from {@link #modelName()}.
     * @return {@code true} when the request should be accepted.
     */
    static boolean matchesModelId(String requested, String loadedModelId) {
        if (requested == null || requested.isBlank()) {
            return true;
        }
        return requested.trim().equals(loadedModelId);
    }

    /**
     * Completes a chat dialog via {@link smile.llm.engine.InferenceEngine}.
     *
     * @param request   the chat completion request.
     * @param publisher the flow publisher that receives streamed token chunks.
     * @return the completion result for the request.
     */
    public ChatCompletion complete(CompletionRequest request, SubmissionPublisher<String> publisher) {
        var handle = submitCompletion(request, publisher);
        try {
            return handle.future().join();
        } catch (java.util.concurrent.CompletionException e) {
            // a failure of this request alone: tell the client what it was instead of a bare internal error
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof smile.llm.GpuMemoryException) {
                    throw new jakarta.ws.rs.WebApplicationException(t.getMessage(), e, 503);
                }
                if (t instanceof IllegalArgumentException) {
                    throw new jakarta.ws.rs.BadRequestException(t.getMessage(), e);
                }
            }
            throw e;
        } finally {
            if (publisher != null) {
                publisher.close();
            }
        }
    }

    /**
     * Submits a chat completion and returns the handle so streaming callers can
     * {@link smile.llm.engine.GenerationHandle#abort()} on client disconnect.
     * Does not close {@code publisher}; the caller owns that lifecycle.
     *
     * @param request   the chat completion request.
     * @param publisher optional streaming publisher; may be {@code null}.
     * @return generation handle whose future completes with the reply.
     */
    public smile.llm.engine.GenerationHandle submitCompletion(
            CompletionRequest request, SubmissionPublisher<String> publisher) {
        Message[] messages = request.messages;
        rejectUnresolvedInternalMedia(messages);
        if (request.logprobs) {
            // no model of this server returns log-probabilities over HTTP: say so instead of answering without them
            throw new jakarta.ws.rs.BadRequestException(
                    "logprobs are not supported by this server; omit logprobs or set it to false");
        }
        smile.llm.ChatOptions chatOptions;
        try {
            chatOptions = request.toChatOptions();
        } catch (IllegalArgumentException e) {
            throw new jakarta.ws.rs.BadRequestException(e.getMessage());
        }
        if (chatOptions.hasTools() && messages != null) {
            for (var m : messages) {
                if (m != null && m.hasMedia()) {
                    throw new jakarta.ws.rs.BadRequestException(
                            "tools and multimodal content in the same request are not supported");
                }
            }
        }
        boolean hasMedia = false;
        if (messages != null) {
            for (var m : messages) {
                if (m != null && m.hasMedia()) {
                    hasMedia = true;
                    break;
                }
            }
        }
        smile.llm.engine.GenerationRequest genReq = null;
        int promptLen = 0;
        var throughput = new TokenThroughputLogger(aggregateThroughput);
        var llmListener = new LlmMetricsListener(llmMetrics);
        var listener = GenerationListeners.compose(
                throughput,
                llmListener,
                publisher != null ? GenerationListeners.toPublisher(publisher) : null);
        try {
            if (hasMedia) {
                if (!(model instanceof GenAiChatModel)) {
                    // the processors of the built-in models open whatever URL they are given
                    GenAiMediaMaterializer.checkUrls(messages);
                }
                if (model instanceof GenAiChatModel) {
                    // Serial GenAI multimodal path materializes files below.
                } else if (model instanceof smile.llm.model.minimax.MiniMax minimax && minimax.isMultimodal()) {
                    smile.llm.model.minimax.MiniMaxMultimodal mm;
                    try {
                        mm = minimax.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        // an unreadable, undecodable or missing image/video is the client's problem
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (model instanceof smile.llm.model.glm.Glm glm && glm.isMultimodal()) {
                    smile.llm.model.glm.GlmMultimodal mm;
                    try {
                        mm = glm.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        // an unreadable, undecodable or missing image is the client's problem
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (model instanceof smile.llm.model.mistral.Mistral5 mistral && mistral.isMultimodal()) {
                    smile.llm.model.mistral.Mistral5Multimodal mm;
                    try {
                        mm = mistral.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        // an unreadable, undecodable or missing image is the client's problem
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (model instanceof smile.llm.model.deepseek.DeepSeek deepseek && deepseek.isMultimodal()) {
                    smile.llm.model.deepseek.DeepSeekMultimodal mm;
                    try {
                        mm = deepseek.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        // an unreadable, undecodable or missing image is the client's problem
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (model instanceof smile.llm.model.inkling.Inkling inkling && inkling.isMultimodal()) {
                    smile.llm.model.inkling.InklingMultimodal mm;
                    try {
                        mm = inkling.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        // an unreadable, undecodable or missing image is the client's problem
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (model instanceof smile.llm.model.inkling.InklingTp tp && tp.isMultimodal()) {
                    smile.llm.model.inkling.InklingMultimodal mm;
                    try {
                        mm = tp.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (model instanceof smile.llm.model.qwen4.Qwen4 q4 && q4.isMultimodal()) {
                    smile.llm.model.qwen4.Qwen4Multimodal mm;
                    try {
                        mm = q4.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    } catch (java.io.IOException e) {
                        throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                } else if (!(model instanceof Qwen qwen) || !qwen.isMultimodal()) {
                    // A client error (HTTP 400), not a server failure: this model is text-only.
                    throw new jakarta.ws.rs.BadRequestException(
                            "Multimodal content requires a vision checkpoint (Qwen3.8, Qwen4, MiniMax-M3, GLM-5.3 or Inkling-2 with its "
                                    + "vision weights) or a GenAI multimodal model; model '" + modelId
                                    + "' is text-only");
                } else {
                    smile.llm.engine.MultimodalPrompt mm;
                    try {
                        mm = qwen.processMultimodal(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), mm.inputIds().length);
                    promptLen = mm.inputIds().length;
                    genReq = smile.llm.engine.GenerationRequest.ofMultimodal(
                            mm, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                }
            }
            if (!hasMedia || !(model instanceof GenAiChatModel)) {
                if (!hasMedia) {
                    int[] prompt;
                    try {
                        prompt = model.encodeChat(messages, chatOptions);
                    } catch (IllegalArgumentException e) {
                        // a dialog the model cannot render, such as one with media placeholders in its text
                        throw new jakarta.ws.rs.BadRequestException(e.getMessage(), e);
                    }
                    int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), prompt.length);
                    promptLen = prompt.length;
                    genReq = smile.llm.engine.GenerationRequest.ofTokens(
                            prompt, maxGenLen, temperature(request), topP(request),
                            request.logprobs, request.seed, listener, chatOptions,
                            speculative, speculativeTokens);
                }
            } else {
                // GenAI multimodal: placeholder request for max tokens / listener only.
                int maxGenLen = request.resolveMaxTokens(model.maxSeqLen(), 0);
                promptLen = 0;
                genReq = smile.llm.engine.GenerationRequest.ofTokens(
                        new int[0], maxGenLen, temperature(request), topP(request),
                        request.logprobs, request.seed, listener, chatOptions,
                        speculative, speculativeTokens);
            }
        } catch (java.io.IOException e) {
            // an unreadable, undecodable or refused image/video is the client's problem
            throw new jakarta.ws.rs.BadRequestException("cannot read media: " + e.getMessage(), e);
        }
        // a prompt that fills the whole context leaves no room for a single token: a client error, as in the OpenAI API
        if (promptLen > 0 && model.maxSeqLen() > 0 && promptLen >= model.maxSeqLen()) {
            throw new jakarta.ws.rs.BadRequestException("This model's maximum context length is " + model.maxSeqLen()
                    + " tokens, but the prompt has " + promptLen + " tokens");
        }
        if (genReq != null && request.minP != null) {
            if (!(request.minP >= 0 && request.minP <= 1)) {
                throw new jakarta.ws.rs.BadRequestException("min_p must be between 0 and 1");
            }
            if (request.minP > 0 && (engine == null || model instanceof GenAiChatModel)) {
                throw new jakarta.ws.rs.BadRequestException("This model does not support min_p");
            }
            genReq = genReq.withMinP(request.minP);
        }
        if (genReq == null) {
            throw new IllegalStateException("Failed to build generation request");
        }
        if (engine != null) {
            var handle = engine.submit(genReq, h -> throughput.setRequestId(h.requestId()));
            logger.infof("Submitted chat requestId=%d promptLen=%d maxGenLen=%d "
                            + "multimodal=%s inFlight=%d queueSize=%d maxInFlight=%d kvFreeSlots=%d",
                    handle.requestId(), promptLen, genReq.maxGenLen(), hasMedia,
                    engine.inFlight(), engine.queueSize(), engine.maxInFlight(),
                    engine.kvFreeSlots());
            handle.future().whenComplete((r, t) -> {
                throughput.finish();
                recordCompletion(llmListener, r, t);
                logger.infof(
                        "Engine stats: requestId=%d queueWaitMsTotal=%d prefillMsTotal=%d "
                                + "decodeMsTotal=%d kvFreePages=%d inFlight=%d queueSize=%d",
                        handle.requestId(),
                        engine.queueWaitMsTotal(), engine.prefillMsTotal(), engine.decodeMsTotal(),
                        engine.kvFreePages(), engine.inFlight(), engine.queueSize());
            });
            return handle;
        }
        var future = new java.util.concurrent.CompletableFuture<ChatCompletion>();
        var handle = smile.llm.engine.GenerationHandle.of(0L, future);
        throughput.setRequestId(handle.requestId());
        try {
            if (hasMedia) {
                if (model instanceof GenAiChatModel) {
                    Message[] materialized = GenAiMediaMaterializer.materialize(messages);
                    ChatCompletion result = model.chat(materialized, genReq.maxGenLen(),
                            temperature(request), topP(request), request.logprobs, request.seed,
                            listener, handle::isAborted);
                    result = smile.llm.tool.ToolCallPostProcessor.apply(result, chatOptions);
                    if (!handle.isAborted()) {
                        future.complete(result);
                    } else {
                        future.completeExceptionally(
                                new java.util.concurrent.CancellationException("aborted"));
                    }
                    return handle;
                }
                throw new UnsupportedOperationException(
                        "Multimodal chat requires a GenAI vision model or Qwen VL + InferenceEngine");
            }
            ChatCompletion result = model.generate(genReq.promptTokens(), genReq.maxGenLen(),
                    temperature(request), topP(request), request.logprobs, request.seed,
                    listener, handle::isAborted);
            result = smile.llm.tool.ToolCallPostProcessor.apply(result, chatOptions);
            if (!handle.isAborted()) {
                future.complete(result);
            } else {
                future.completeExceptionally(
                        new java.util.concurrent.CancellationException("aborted"));
            }
        } catch (Throwable t) {
            future.completeExceptionally(t);
        } finally {
            throughput.finish();
            recordCompletion(llmListener, null, null);
        }
        return handle;
    }

    private static void rejectUnresolvedInternalMedia(Message[] messages) {
        if (messages == null) {
            return;
        }
        for (Message m : messages) {
            if (m == null || !m.hasMedia()) {
                continue;
            }
            for (var part : m.parts()) {
                String url = null;
                if (part instanceof smile.llm.ImageUrlPart img) {
                    url = img.url();
                } else if (part instanceof smile.llm.VideoUrlPart vid) {
                    url = vid.url();
                } else if (part instanceof smile.llm.AudioUrlPart aud) {
                    url = aud.url();
                }
                if (url != null && url.contains("/api/v1/media/")) {
                    throw new jakarta.ws.rs.BadRequestException(
                            "Internal /api/v1/media/ URLs must be resolved to inline data:<mime>;base64,... URIs before calling smile-serve");
                }
            }
        }
    }

    /**
     * Records the end-of-request LLM metrics from the per-request listener.
     *
     * @param listener the per-request metrics listener.
     * @param result   the completion result, or {@code null} on failure.
     * @param error    the failure, or {@code null} on success.
     */
    private void recordCompletion(LlmMetricsListener listener, ChatCompletion result, Throwable error) {
        int prompt = listener.promptTokens();
        int generated = listener.generatedTokens();
        if (result != null) {
            if (result.promptTokens() != null && result.promptTokens().length > 0) {
                prompt = result.promptTokens().length;
            }
            if (result.completionTokens() != null && result.completionTokens().length > 0) {
                generated = result.completionTokens().length;
            }
        }
        for (LlmMetrics sink : llmMetrics) {
            sink.recordPromptTokens(prompt);
            sink.recordGenerationTokens(generated);
            long elapsed = listener.elapsedNanos();
            sink.recordDuration("e2e_request_latency", elapsed);
            long ttft = listener.timeToFirstTokenNanos();
            if (ttft >= 0L) {
                sink.recordDuration("request_prefill_time", ttft);
                sink.recordDuration("request_decode_time", Math.max(0L, elapsed - ttft));
            }
            if (generated > 0) {
                sink.recordDuration("request_time_per_output_token", elapsed / generated);
            }
            if (error == null && result != null) {
                sink.recordSuccess(result.reason());
            }
        }
    }

    /**
     * Loads a chat model from a local checkpoint directory.
     * Dispatches on {@code config.json} {@code model_type} / {@code architectures}.
     */
    private LanguageModel loadFromLocal(Path localPath, ChatServiceConfig config,
                                        double memFraction, String kvDtype, int pageSize)
            throws Exception {
        if (isQwenCheckpoint(localPath)) {
            var parallel = parallelConfig(config);
            try {
                smile.llm.quant.QuantBackendOverride.set(config.quantization());
                return Qwen.build(localPath.toString(),
                        config.maxBatchSize(), config.maxSeqLen(), parallel.devices()[0],
                        memFraction, kvDtype, pageSize, parallel, config.modelLoaderThreads(),
                        speculativeRows(config), config.speculativeTokens());
            } finally {
                smile.llm.quant.QuantBackendOverride.clear();
            }
        }
        if (isOcrCheckpoint(localPath)) {
            var devices = parallelConfig(config).devices();
            if (devices.length > 1) {
                throw new IllegalArgumentException("MiniCPM-OCR runs on one device");
            }
            return smile.ocr.model.minicpmocr.MiniCPMOcr.build(localPath.toString(),
                    config.maxBatchSize(), config.maxSeqLen(), devices[0],
                    memFraction, kvDtype, pageSize, config.modelLoaderThreads());
        }
        if (isMistral5Checkpoint(localPath)) {
            byte[] devices = parallelConfig(config).devices();
            logger.infof("Loading Mistral 5 from %s on %d device(s)", localPath, devices.length);
            return smile.llm.model.mistral.Mistral5.build(localPath.toString(), 0, config.maxSeqLen(), devices,
                    Math.max(1, config.maxBatchSize()), config.speculative());
        }
        if (isMiniMaxCheckpoint(localPath)) {
            return buildMiniMax(localPath.toString(), config, memFraction, pageSize);
        }
        if (isDeepSeekCheckpoint(localPath)) {
            return buildDeepSeek(localPath.toString(), config);
        }
        if (isGlmCheckpoint(localPath)) {
            return buildGlm(localPath.toString(), config);
        }
        if (isQwen4Checkpoint(localPath)) {
            byte device = parallelConfig(config).devices()[0];
            logger.infof("Loading Qwen4 from %s on cuda:%d", localPath, device);
            return smile.llm.model.qwen4.Qwen4.build(localPath.toString(), 0, config.maxSeqLen(), device);
        }
        if (isInklingCheckpoint(localPath)) {
            return buildInkling(localPath.toString(), config);
        }
        String tokenizerPath = resolveLocalTokenizer(localPath);
        try {
            smile.llm.quant.QuantBackendOverride.set(config.quantization());
            return Llama.build(localPath.toString(), tokenizerPath,
                    config.maxBatchSize(), config.maxSeqLen(), parallelConfig(config).devices()[0],
                    memFraction, kvDtype, pageSize, config.modelLoaderThreads());
        } finally {
            smile.llm.quant.QuantBackendOverride.clear();
        }
    }

    /**
     * Builds a {@link smile.llm.parallel.ParallelConfig} from chat settings.
     *
     * <p>{@code smile.chat.devices} is either a single index ({@code 0}) or a
     * comma-separated TP list ({@code 0,7}). With one device and
     * {@code tensor-parallel-size=N>1}, consecutive devices
     * {@code d .. d+N-1} are used.
     */
    static smile.llm.parallel.ParallelConfig parallelConfig(ChatServiceConfig config) {
        int pp = config.pipelineParallelSize();
        if (pp != 1) {
            throw new IllegalArgumentException(
                    "smile.chat.pipeline-parallel-size must be 1 until PP is implemented");
        }

        byte[] devices = parseDevices(config);
        if (devices.length <= 1) {
            return smile.llm.parallel.ParallelConfig.single(devices[0]);
        }
        int tp = config.tensorParallelSize();
        if (tp > 1 && tp != devices.length) {
            throw new IllegalArgumentException(
                    "smile.chat.devices length (" + devices.length
                            + ") must equal smile.chat.tensor-parallel-size (" + tp + ")");
        }
        return smile.llm.parallel.ParallelConfig.tensorParallel(devices);
    }

    /**
     * Parses {@code smile.chat.devices}. A single value is the base device;
     * with {@code tensor-parallel-size > 1} it expands to consecutive indices.
     * Multiple comma-separated values are the explicit TP device list.
     */
    static byte[] parseDevices(ChatServiceConfig config) {
        String raw = config.devices();
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("smile.chat.devices must not be blank");
        }
        String[] parts = raw.split(",");
        byte[] parsed = new byte[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i].trim();
            try {
                int idx = Integer.parseInt(part);
                if (idx < Byte.MIN_VALUE || idx > Byte.MAX_VALUE) {
                    throw new IllegalArgumentException("device index out of byte range: " + idx);
                }
                parsed[i] = (byte) idx;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "Invalid smile.chat.devices entry '" + part
                                + "' (expected integer or comma-separated list, e.g. 0 or 0,7)", e);
            }
        }
        if (parsed.length > 1) {
            return parsed;
        }

        // Single base device: expand to consecutive ranks when tp > 1.
        int tp = Math.max(1, config.tensorParallelSize());
        if (tp == 1) {
            return parsed;
        }
        byte[] devices = new byte[tp];
        for (int i = 0; i < tp; i++) {
            devices[i] = (byte) (parsed[0] + i);
        }
        return devices;
    }

    /**
     * Returns {@code true} when {@code config.json} identifies a MiniMax-M3 checkpoint
     * ({@code model_type} {@code minimax_m3*} or an {@code architectures} entry {@code MiniMaxM3*}).
     */
    static boolean isMiniMaxCheckpoint(Path checkpointDir) throws IOException {
        Path configJson = checkpointDir.resolve("config.json");
        if (!Files.isRegularFile(configJson)) {
            return false;
        }
        JsonNode root = new ObjectMapper().readTree(configJson.toFile());
        String modelType = root.has("model_type") ? root.get("model_type").asString() : "";
        if (modelType.startsWith("minimax_m3")) {
            return true;
        }
        if (root.has("architectures") && root.get("architectures").isArray()) {
            for (JsonNode n : root.get("architectures")) {
                String arch = n.asString();
                if (arch != null && arch.startsWith("MiniMaxM3")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns {@code true} when a Hugging Face repo id names a MiniMax-M3 model. */
    static boolean isMiniMaxRepoId(String modelSpec) {
        return modelSpec != null && modelSpec.toLowerCase(java.util.Locale.ROOT).contains("minimax-m3");
    }

    /**
     * Returns {@code true} when {@code config.json} identifies a DeepSeek-V4 checkpoint
     * ({@code model_type} {@code deepseek_v4*} or an {@code architectures} entry {@code DeepseekV4*}).
     */
    static boolean isDeepSeekCheckpoint(Path checkpointDir) throws IOException {
        Path configJson = checkpointDir.resolve("config.json");
        if (!Files.isRegularFile(configJson)) {
            return false;
        }
        JsonNode root = new ObjectMapper().readTree(configJson.toFile());
        String modelType = root.has("model_type") ? root.get("model_type").asString() : "";
        if (modelType.startsWith("deepseek_v4")) {
            return true;
        }
        if (root.has("architectures") && root.get("architectures").isArray()) {
            for (JsonNode n : root.get("architectures")) {
                String arch = n.asString();
                if (arch != null && arch.startsWith("DeepseekV4")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code config.json} identifies a GLM-5.x checkpoint ({@code model_type} {@code glm5_next*}
     * or an {@code architectures} entry {@code Glm5Next*}).
     */
    static boolean isGlmCheckpoint(Path checkpointDir) throws IOException {
        Path configJson = checkpointDir.resolve("config.json");
        if (!Files.isRegularFile(configJson)) {
            return false;
        }
        JsonNode root = new ObjectMapper().readTree(configJson.toFile());
        String modelType = root.has("model_type") ? root.get("model_type").asString() : "";
        if (modelType.startsWith("glm5_next")) {
            return true;
        }
        if (root.has("architectures") && root.get("architectures").isArray()) {
            for (JsonNode n : root.get("architectures")) {
                String arch = n.asString();
                if (arch != null && arch.startsWith("Glm5Next")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns {@code true} when {@code config.json} identifies a Qwen4 checkpoint ({@code model_type} {@code qwen4*} or an
     * {@code architectures} entry {@code Qwen4*}).
     */
    static boolean isQwen4Checkpoint(Path checkpointDir) throws IOException {
        Path configJson = checkpointDir.resolve("config.json");
        if (!Files.isRegularFile(configJson)) {
            return false;
        }
        JsonNode root = new ObjectMapper().readTree(configJson.toFile());
        String modelType = root.has("model_type") ? root.get("model_type").asString() : "";
        if (modelType.startsWith("qwen4")) {
            return true;
        }
        if (root.has("architectures") && root.get("architectures").isArray()) {
            for (JsonNode n : root.get("architectures")) {
                String arch = n.asString();
                if (arch != null && arch.startsWith("Qwen4")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns {@code true} when a Hugging Face repo id names a Qwen4 model. */
    static boolean isQwen4RepoId(String modelSpec) {
        return modelSpec != null && modelSpec.toLowerCase(java.util.Locale.ROOT).matches(".*qwen4-.*");
    }

    /** Returns {@code true} when a Hugging Face repo id names a GLM-5.x model. */
    static boolean isGlmRepoId(String modelSpec) {
        return modelSpec != null && modelSpec.toLowerCase(java.util.Locale.ROOT).matches(".*glm-5(\\.\\d+)?-.*|.*glm-5(\\.\\d+)?$");
    }

    /**
     * Resolves auxiliary GPU placement (vision tower and DSpark draft) from {@link ChatServiceConfig}
     * (falling back to JVM system properties, environment variables, and automatic multi-GPU balancing).
     */
    static smile.llm.parallel.AuxDevicePlacement auxDevicePlacement(ChatServiceConfig config, byte[] devices) {
        return smile.llm.parallel.AuxDevicePlacement.resolve(
                devices, config.visionDevice(), config.dsparkDevice()).withDraft(config.speculative());
    }

    /**
     * Loads GLM-5.3-Flash with its routed experts spread over {@code smile.chat.devices} (expert parallelism). The weights
     * come in the checkpoint's own FP8 format; {@code smile.chat.quantization} has no effect. One request slot of the
     * linear-attention state pools is reserved per batch entry ({@code smile.chat.max-batch-size}).
     */
    private LanguageModel buildGlm(String checkpointDir, ChatServiceConfig config) throws Exception {
        byte[] devices = parallelConfig(config).devices();
        var placement = auxDevicePlacement(config, devices);
        logger.infof("Loading GLM-5.x from %s on %d device(s) for %d concurrent request(s)", checkpointDir, devices.length,
                Math.max(1, config.maxBatchSize()));
        return smile.llm.model.glm.Glm.build(checkpointDir, 0, config.maxSeqLen(), devices,
                Math.max(1, config.maxBatchSize()), placement);
    }

    /**
     * Returns {@code true} when {@code config.json} identifies an Inkling-2 checkpoint ({@code model_type}
     * {@code inkling2*} or an {@code architectures} entry {@code Inkling2*}).
     */
    static boolean isInklingCheckpoint(Path checkpointDir) throws IOException {
        Path configJson = checkpointDir.resolve("config.json");
        if (!Files.isRegularFile(configJson)) {
            return false;
        }
        JsonNode root = new ObjectMapper().readTree(configJson.toFile());
        String modelType = root.has("model_type") ? root.get("model_type").asString() : "";
        if (modelType.startsWith("inkling2")) {
            return true;
        }
        if (root.has("architectures") && root.get("architectures").isArray()) {
            for (JsonNode n : root.get("architectures")) {
                String arch = n.asString();
                if (arch != null && arch.startsWith("Inkling2")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Returns {@code true} when a Hugging Face repo id names an Inkling-2 model. */
    static boolean isInklingRepoId(String modelSpec) {
        return modelSpec != null && modelSpec.toLowerCase(java.util.Locale.ROOT).contains("inkling-2");
    }

    /**
     * Loads Inkling-2: Mini on the first device of {@code smile.chat.devices}, or sharded over all of them when several are
     * given (Small needs 8 x 80 GB). The weights come in the checkpoint's own NVFP4/MXFP8 formats;
     * {@code smile.chat.quantization} has no effect. Text only.
     */
    private LanguageModel buildInkling(String checkpointDir, ChatServiceConfig config) throws Exception {
        byte[] devices = parallelConfig(config).devices();
        var placement = auxDevicePlacement(config, devices);
        if (devices.length > 1) {
            // Inkling-2-Small (594B) does not fit one GPU: attention by head and the experts by block over the devices
            logger.infof("Loading Inkling-2 from %s sharded over %d devices", checkpointDir, devices.length);
            return smile.llm.model.inkling.InklingTp.build(checkpointDir, 0, config.maxSeqLen(), placement, devices);
        }
        smile.llm.model.inkling.InklingModelArgs args =
                smile.llm.model.inkling.InklingModelArgs.fromCheckpoint(checkpointDir, config.maxSeqLen());
        if (args.dim() > 2304) {
            throw new IllegalArgumentException("Inkling-2-Small does not fit one GPU; set smile.chat.devices to the GPUs "
                    + "to shard it over (for example 0,1,2,3,4,5,6,7)");
        }
        logger.infof("Loading Inkling-2 from %s on device %d", checkpointDir, devices[0]);
        return smile.llm.model.inkling.Inkling.build(checkpointDir, 0, config.maxSeqLen(), devices[0], placement);
    }

    /** Returns {@code true} when a Hugging Face repo id names a DeepSeek-V4 model. */
    static boolean isDeepSeekRepoId(String modelSpec) {
        return modelSpec != null && modelSpec.toLowerCase(java.util.Locale.ROOT).contains("deepseek-v4");
    }

    /**
     * Loads DeepSeek-V4.1 with its routed experts spread over {@code smile.chat.devices} (expert parallelism).
     * The weights come in the checkpoint's own formats; {@code smile.chat.quantization} has no effect.
     */
    private LanguageModel buildDeepSeek(String checkpointDir, ChatServiceConfig config) throws Exception {
        byte[] devices = parallelConfig(config).devices();
        var placement = auxDevicePlacement(config, devices);
        logger.infof("Loading DeepSeek-V4 from %s on %d device(s)", checkpointDir, devices.length);
        return smile.llm.model.deepseek.DeepSeek.build(checkpointDir, 0, config.maxSeqLen(), devices, placement);
    }

    /**
     * Loads MiniMax-M3 with its routed experts spread over {@code smile.chat.devices} (expert parallelism;
     * {@code smile.chat.tensor-parallel-size} is the number of devices). {@code smile.chat.quantization} picks
     * how MXFP8 weights run: {@code auto}, {@code marlin}, {@code fp8} (Hopper+), or {@code dense}
     * (dequantize while loading). The KV cache uses the compute dtype.
     */
    private LanguageModel buildMiniMax(String checkpointDir, ChatServiceConfig config,
                                       double memFraction, int pageSize) throws Exception {
        String quantization = config.quantization() == null ? "auto" : config.quantization().trim().toLowerCase();
        String weightMode = switch (quantization) {
            case "", "auto" -> null;
            case "dense" -> "dequant";
            case "marlin", "fp8" -> quantization;
            default -> throw new IllegalArgumentException(
                    "smile.chat.quantization=" + quantization + " is not supported for MiniMax-M3 "
                            + "(use auto, marlin, fp8 or dense)");
        };
        byte[] devices = parallelConfig(config).devices();
        var placement = auxDevicePlacement(config, devices);
        logger.infof("Loading MiniMax-M3 from %s on %d device(s), weight mode %s",
                checkpointDir, devices.length, weightMode == null ? "auto" : weightMode);
        return MiniMax.build(checkpointDir, config.maxBatchSize(), config.maxSeqLen(), devices,
                memFraction, pageSize, weightMode, null, config.speculative(), placement);
    }

    /**
     * Returns {@code true} when {@code config.json} identifies a Qwen3.5 hybrid checkpoint.
     */
    static boolean isQwenCheckpoint(Path checkpointDir) throws IOException {
        Path configJson = checkpointDir.resolve("config.json");
        if (!Files.isRegularFile(configJson)) {
            return false;
        }
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(configJson.toFile());
        String modelType = root.has("model_type") ? root.get("model_type").asString() : "";
        if (modelType.startsWith("qwen3_5")) {
            return true;
        }
        if (root.has("architectures") && root.get("architectures").isArray()) {
            for (JsonNode n : root.get("architectures")) {
                String arch = n.asString();
                if (arch != null && arch.startsWith("Qwen3_5")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Downloads HuggingFace-format model files and returns a loaded language model.
     *
     * <p>Downloads {@code config.json}, {@code model.safetensors.index.json} (when
     * present), every safetensors shard listed in the index, and the tokenizer
     * files required by the architecture (SentencePiece for Llama, vocab/merges
     * or {@code tokenizer.json} for Qwen).
     *
     * @param config the chat service configuration; {@code config.model()} is the HF repo ID.
     * @param memFractionStatic static-region fraction of total GPU memory (SGLang-style).
     * @param kvCacheDtype optional KV-cache dtype override ({@code null} = auto).
     * @param pageSize tokens per radix / KV pool page.
     * @return the loaded language model.
     * @throws Exception if a required file cannot be downloaded or the model fails to load.
     */
    private LanguageModel loadFromHuggingFace(ChatServiceConfig config, String repoId,
                                              double memFractionStatic,
                                              String kvCacheDtype, int pageSize) throws Exception {
        boolean configCached = HuggingFaceHub.tryLoadFromCache(repoId, "config.json").isPresent();
        if (configCached) {
            logger.infof("Resolving model '%s' from local Hugging Face cache...", repoId);
        } else {
            logger.infof("Model '%s' not found in local cache. Downloading from Hugging Face Hub...", repoId);
        }

        Path configPath = HuggingFaceHub.download(repoId, "config.json");
        Path checkpoint = configPath.getParent();
        String revision = snapshotRevision(checkpoint);
        if (configCached) {
            logger.infof("Using cached snapshot: %s", checkpoint);
        } else {
            logger.infof("Downloaded config.json to %s", checkpoint);
        }

        Set<String> shards = resolveSafeTensorShards(checkpoint, repoId, revision);
        downloadSafeTensorShards(repoId, revision, shards, config.modelLoaderThreads());

        downloadHuggingFaceSupportFiles(checkpoint, repoId, revision, config.modelLoaderThreads(), config.speculative());
        return loadFromLocal(checkpoint, config, memFractionStatic, kvCacheDtype, pageSize);
    }

    /**
     * Returns the 40-character commit SHA when {@code checkpoint} is a Hugging Face
     * {@code snapshots/<commit>} directory, or {@code "main"} otherwise. Pinning
     * companion downloads to the snapshot's commit prevents files from landing in a
     * newer upstream snapshot directory (or advancing {@code refs/main}) when
     * {@code config.json} was resolved from cache.
     */
    static String snapshotRevision(Path checkpoint) {
        if (checkpoint != null) {
            Path name = checkpoint.getFileName();
            Path parent = checkpoint.getParent();
            if (name != null && parent != null
                    && "snapshots".equals(String.valueOf(parent.getFileName()))
                    && name.toString().matches("[0-9a-fA-F]{40}")) {
                return name.toString();
            }
        }
        return "main";
    }

    private static Optional<Path> tryLoadModelFileFromCache(String repoId, String revision, String filename) {
        return HuggingFaceHub.tryLoadFromCache(repoId, filename, HuggingFaceHub.RepoType.MODEL, revision, null);
    }

    private static Path downloadModelFile(String repoId, String revision, String filename) throws IOException {
        return HuggingFaceHub.download(repoId, filename, HuggingFaceHub.RepoType.MODEL, revision,
                null, null, false, false);
    }

    private static Map<String, Path> downloadModelFiles(String repoId, String revision,
                                                        List<String> filenames, int threads,
                                                        boolean ignoreMissing) throws IOException {
        return HuggingFaceHub.downloadFiles(repoId, filenames, HuggingFaceHub.RepoType.MODEL, revision,
                null, null, false, false, threads, ignoreMissing);
    }

    /**
     * Returns optional architecture-specific files to fetch from Hugging Face Hub
     * alongside {@code config.json}, weights, and tokenizer files.
     */
    static List<String> huggingFaceOptionalFiles(Path checkpoint) throws IOException {
        if (isQwenCheckpoint(checkpoint)) {
            return List.of("tokenizer_config.json", "chat_template.jinja",
                    "preprocessor_config.json", "video_preprocessor_config.json");
        }
        if (isOcrCheckpoint(checkpoint)) {
            return List.of("tokenizer_config.json", "chat_template.jinja", "preprocessor_config.json",
                    "processor_config.json", "generation_config.json");
        }
        if (isDeepSeekCheckpoint(checkpoint)) {
            return List.of("engram_small.safetensors");
        }
        if (isGlmCheckpoint(checkpoint)) {
            return List.of("processor_config.json");
        }
        if (isQwen4Checkpoint(checkpoint)) {
            return List.of("tokenizer-compat/tokenizer.json", "tokenizer-compat/vocab.json", "tokenizer-compat/merges.txt",
                    "tokenizer-compat/tokenizer_config.json", "generation_config.json", "tokenizer_config.json",
                    "preprocessor_config.json", "processor_config.json", "video_preprocessor_config.json");
        }
        if (isInklingCheckpoint(checkpoint)) {
            return List.of("hf_quant_config.json", "mtp.safetensors");
        }
        return List.of();
    }

    /**
     * Downloads tokenizer and architecture-specific auxiliary files from Hugging Face Hub.
     */
    private void downloadHuggingFaceSupportFiles(Path checkpoint, String repoId, String revision,
                                                 int modelLoaderThreads, boolean speculative)
            throws IOException {
        if (isQwenCheckpoint(checkpoint)) {
            resolveHuggingFaceQwenTokenizer(repoId, revision, modelLoaderThreads);
        } else if (isQwen4Checkpoint(checkpoint)) {
            logger.infof("Qwen4 tokenizer files come with the auxiliary files of %s", repoId);
        } else if (isOcrCheckpoint(checkpoint)
                || isMiniMaxCheckpoint(checkpoint)
                || isDeepSeekCheckpoint(checkpoint)
                || isGlmCheckpoint(checkpoint)
                || isInklingCheckpoint(checkpoint)) {
            boolean wasCached = tryLoadModelFileFromCache(repoId, revision, "tokenizer.json").isPresent();
            Path tok = downloadModelFile(repoId, revision, "tokenizer.json");
            if (wasCached) {
                logger.debugf("Using cached tokenizer file: %s", tok);
            } else {
                logger.infof("Downloaded tokenizer file: %s", tok);
            }
        } else {
            resolveHuggingFaceTokenizer(repoId, revision);
        }
        List<String> optionalFiles = huggingFaceOptionalFiles(checkpoint);
        if (!optionalFiles.isEmpty()) {
            Set<String> alreadyCached = new LinkedHashSet<>();
            for (String f : optionalFiles) {
                if (tryLoadModelFileFromCache(repoId, revision, f).isPresent()) {
                    alreadyCached.add(f);
                }
            }
            try {
                Map<String, Path> downloaded = downloadModelFiles(
                        repoId, revision, optionalFiles, modelLoaderThreads, true);
                for (var entry : downloaded.entrySet()) {
                    if (alreadyCached.contains(entry.getKey())) {
                        logger.debugf("Using cached auxiliary file: %s", entry.getValue());
                    } else {
                        logger.infof("Downloaded auxiliary file: %s", entry.getValue());
                    }
                }
            } catch (IOException e) {
                logger.warnf("Could not fetch optional auxiliary files %s for %s (%s); continuing with cached snapshot",
                        optionalFiles, repoId, e.getMessage());
            }
        }
        if (isMiniMaxCheckpoint(checkpoint) && speculative && !"0".equals(System.getenv("SMILE_MINIMAX_DSPARK"))) {
            downloadMiniMaxDsparkFiles(checkpoint, repoId, revision, modelLoaderThreads);
        }
    }

    /**
     * Downloads the optional MiniMax DSpark draft directory ({@code dspark/config.json},
     * {@code dspark/model.safetensors.index.json}, and its weight shards) into the pinned
     * Hugging Face snapshot when present in the repository.
     */
    private void downloadMiniMaxDsparkFiles(Path checkpoint, String repoId, String revision, int modelLoaderThreads) {
        Path configPath = checkpoint.resolve("dspark/config.json");
        if (!Files.isRegularFile(configPath)) {
            try {
                configPath = downloadModelFile(repoId, revision, "dspark/config.json");
                logger.infof("Downloaded DSpark draft config: %s", configPath);
            } catch (FileNotFoundException e) {
                logger.debugf("No dspark/config.json in %s at %s; skipping optional DSpark draft", repoId, revision);
                return;
            } catch (IOException e) {
                logger.warnf("Could not fetch optional dspark/config.json for %s (%s); continuing without DSpark",
                        repoId, e.getMessage());
                return;
            }
        }
        Path indexPath = checkpoint.resolve("dspark/model.safetensors.index.json");
        if (!Files.isRegularFile(indexPath)) {
            try {
                indexPath = downloadModelFile(repoId, revision, "dspark/model.safetensors.index.json");
                logger.infof("Downloaded DSpark draft index: %s", indexPath);
            } catch (IOException e) {
                logger.warnf("Could not fetch optional dspark/model.safetensors.index.json for %s (%s); continuing without DSpark",
                        repoId, e.getMessage());
                return;
            }
        }
        try {
            Set<String> dsparkShards = resolveMiniMaxDsparkShards(indexPath);
            downloadSafeTensorShards(repoId, revision, dsparkShards, modelLoaderThreads);
        } catch (IOException e) {
            logger.warnf("Could not fetch optional DSpark draft shards for %s (%s); continuing without DSpark",
                    repoId, e.getMessage());
        }
    }

    /**
     * Resolves repository-relative safetensors shard paths from a MiniMax {@code dspark/model.safetensors.index.json}.
     */
    static Set<String> resolveMiniMaxDsparkShards(Path dsparkIndexPath) throws IOException {
        Set<String> shards = new LinkedHashSet<>();
        for (String shard : parseSafeTensorIndex(dsparkIndexPath)) {
            shards.add(shard.startsWith("dspark/") ? shard : "dspark/" + shard);
        }
        return shards;
    }

    /**
     * Downloads Qwen tokenizer files ({@code tokenizer.json}, and optionally
     * {@code vocab.json}/{@code merges.txt}).
     */
    private void resolveHuggingFaceQwenTokenizer(String repoId, String revision, int modelLoaderThreads) throws IOException {
        List<String> candidates = List.of("tokenizer.json", "vocab.json", "merges.txt");
        Set<String> alreadyCached = new LinkedHashSet<>();
        for (String c : candidates) {
            if (tryLoadModelFileFromCache(repoId, revision, c).isPresent()) {
                alreadyCached.add(c);
            }
        }
        Map<String, Path> downloaded = downloadModelFiles(repoId, revision, candidates, modelLoaderThreads, true);
        if (downloaded.isEmpty()) {
            throw new IOException("No Qwen tokenizer files found in Hugging Face repository: " + repoId);
        }
        for (var entry : downloaded.entrySet()) {
            if (alreadyCached.contains(entry.getKey())) {
                logger.debugf("Using cached tokenizer file: %s", entry.getValue());
            } else {
                logger.infof("Downloaded tokenizer file: %s", entry.getValue());
            }
        }
    }

    /**
     * Downloads safetensors shards concurrently.
     */
    private void downloadSafeTensorShards(String repoId, String revision, Set<String> shards, int modelLoaderThreads)
            throws IOException {
        if (shards == null || shards.isEmpty()) {
            return;
        }
        int cachedCount = 0;
        for (String shard : shards) {
            if (tryLoadModelFileFromCache(repoId, revision, shard).isPresent()) {
                cachedCount++;
            }
        }
        HuggingFaceHub.downloadFiles(repoId, shards, HuggingFaceHub.RepoType.MODEL, revision,
                null, null, false, false, modelLoaderThreads, false);
        int downloadedCount = shards.size() - cachedCount;
        if (downloadedCount == 0) {
            logger.infof("Verified %d cached weight shard(s) for %s", shards.size(), repoId);
        } else {
            logger.infof("Downloaded %d weight shard(s) for %s (%d cached)",
                    downloadedCount, repoId, cachedCount);
        }
    }

    /**
     * Resolves the list of safetensors shard filenames for a HuggingFace repo.
     * Prefers {@code model.safetensors.index.json}; falls back to a single
     * {@code model.safetensors} or {@code model-00001-of-00001.safetensors} file.
     */
    static Set<String> resolveSafeTensorShards(Path checkpoint, String repoId, String revision) throws IOException {
        if (checkpoint != null) {
            Path localIndex = checkpoint.resolve("model.safetensors.index.json");
            if (Files.isRegularFile(localIndex)) {
                return parseSafeTensorIndex(localIndex);
            }
            for (String single : new String[]{"model.safetensors", "model-00001-of-00001.safetensors"}) {
                if (Files.isRegularFile(checkpoint.resolve(single))) {
                    Set<String> shards = new LinkedHashSet<>();
                    shards.add(single);
                    return shards;
                }
            }
        }

        Set<String> shards = new LinkedHashSet<>();
        try {
            Path indexPath = downloadModelFile(repoId, revision, "model.safetensors.index.json");
            return parseSafeTensorIndex(indexPath);
        } catch (FileNotFoundException e) {
            logger.debugf("No model.safetensors.index.json in %s; trying model.safetensors", repoId);
        }

        // Single-file checkpoint.
        try {
            downloadModelFile(repoId, revision, "model.safetensors");
            shards.add("model.safetensors");
            return shards;
        } catch (FileNotFoundException e) {
            logger.debugf("No model.safetensors in %s; trying model-00001-of-00001.safetensors", repoId);
        }
        downloadModelFile(repoId, revision, "model-00001-of-00001.safetensors");
        shards.add("model-00001-of-00001.safetensors");
        return shards;
    }

    private static Set<String> parseSafeTensorIndex(Path indexPath) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(indexPath.toFile());
        JsonNode weightMap = root.get("weight_map");
        if (weightMap == null || !weightMap.isObject()) {
            throw new IOException("Invalid model.safetensors.index.json: missing weight_map");
        }
        Set<String> shards = new LinkedHashSet<>();
        for (var entry : weightMap.properties()) {
            shards.add(entry.getValue().asString());
        }
        return shards;
    }

    /**
     * Finds a Llama tokenizer under a local HF-layout checkpoint directory.
     *
     * <p>Tries {@code original/tokenizer.model} (Meta Llama 3+), {@code tokenizer.model},
     * then HuggingFace {@code tokenizer.json} (AWQ/GPTQ repos).
     *
     * @param checkpointDir local model directory.
     * @return absolute path to the tokenizer file.
     * @throws IOException if no candidate exists.
     */
    static String resolveLocalTokenizer(Path checkpointDir) throws IOException {
        String[] candidates = {
                "original/tokenizer.model", "tokenizer.model", "tokenizer.json"
        };
        for (String candidate : candidates) {
            Path path = checkpointDir.resolve(candidate);
            if (Files.isRegularFile(path)) {
                return path.toAbsolutePath().normalize().toString();
            }
        }
        throw new IOException(
                "No Llama tokenizer found under " + checkpointDir
                        + " (tried original/tokenizer.model, tokenizer.model, tokenizer.json)");
    }

    /**
     * Downloads a Llama tokenizer from a Hugging Face repo.
     *
     * <p>Tries {@code original/tokenizer.model}, {@code tokenizer.model}, then
     * {@code tokenizer.json} (quantized Hub cards often ship only the latter).
     *
     * @param repoId   Hugging Face repository id.
     * @param revision git revision or snapshot commit hash.
     * @return path to the downloaded tokenizer file.
     * @throws IOException if no candidate can be downloaded.
     */
    private String resolveHuggingFaceTokenizer(String repoId, String revision) throws IOException {
        String[] candidates = {
                "original/tokenizer.model", "tokenizer.model", "tokenizer.json"
        };
        for (String candidate : candidates) {
            Optional<Path> cached = tryLoadModelFileFromCache(repoId, revision, candidate);
            if (cached.isPresent()) {
                logger.debugf("Using cached tokenizer: %s", cached.get());
                return cached.get().toString();
            }
        }
        for (String candidate : candidates) {
            try {
                Path path = downloadModelFile(repoId, revision, candidate);
                if (!Files.isRegularFile(path)) {
                    logger.warnf("Tokenizer candidate '%s' is not a readable file: %s", candidate, path);
                    continue;
                }
                logger.infof("Downloaded tokenizer: %s", path);
                return path.toString();
            } catch (FileNotFoundException ignored) {
                logger.debugf("Tokenizer not found at '%s'", candidate);
            }
        }
        throw new IOException(
                "No Llama tokenizer found in Hugging Face repository: " + repoId
                        + " (tried original/tokenizer.model, tokenizer.model, tokenizer.json)");
    }
}
