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
package smile.serve.rerank;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import io.quarkus.arc.All;
import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;
import org.jboss.logging.Logger;
import smile.deep.tensor.Device;
import smile.rerank.RerankModel;
import smile.rerank.model.qwen.Qwen3Reranker;
import smile.serve.model.ModelKind;
import smile.serve.model.ModelObject;
import smile.serve.model.ModelSpecs;
import smile.serve.model.OpenAiModelContributor;
import smile.util.HuggingFaceHub;

/**
 * Holds the reranker and runs requests on it, one at a time in the order of
 * arrival. The documents of a request share forward passes.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@ApplicationScoped
public class RerankService implements OpenAiModelContributor {
    private static final Logger logger = Logger.getLogger(RerankService.class);
    private static final List<String> FILES = List.of(Qwen3Reranker.LOGIT_SCORE,
            "tokenizer.json", "tokenizer_config.json");

    private final RerankServiceConfig config;
    private final List<RerankMetrics> metrics;
    private final Semaphore places;
    private final ReentrantLock turn = new ReentrantLock(true);
    private volatile RerankModel model;
    private volatile String modelId = "unknown";
    private volatile long createdAt;

    /**
     * Loads the configured model. A failure leaves the service up with
     * reranking unavailable, as for the chat model.
     *
     * @param config the configuration.
     * @param metrics the metric sinks.
     */
    @Inject
    public RerankService(RerankServiceConfig config, @All List<RerankMetrics> metrics) {
        this.config = config;
        this.metrics = metrics;
        this.places = new Semaphore(config.maxPending());
        Optional<String> spec = config.model().filter(s -> !s.isBlank());
        if (spec.isEmpty()) return;

        try {
            use(load(spec.get().strip()), config.servedModelName().filter(s -> !s.isBlank())
                    .orElseGet(() -> publicName(spec.get().strip())));
        } catch (Exception ex) {
            logger.warnf(ex, "Failed to load reranker '%s'; reranking will return HTTP 503", spec.get());
        }
    }

    private RerankModel load(String spec) throws IOException {
        Path directory = Path.of(spec);
        if (!Files.isDirectory(directory) && ModelSpecs.looksLikeHuggingFaceRepoId(spec)) {
            directory = download(spec);
        }
        Device device = Device.preferredDevice().isCUDA() ? Device.CUDA((byte) config.device()) : Device.CPU();
        logger.infof("Loading reranker from %s on %s", directory, device);
        Qwen3Reranker reranker = Qwen3Reranker.load(directory, device);
        reranker.setMaxInputTokens(config.maxInputTokens());
        reranker.setMaxRequestTokens(config.maxRequestTokens());
        reranker.setMaxBatchTokens(config.maxBatchTokens());
        return reranker;
    }

    private static Path download(String spec) throws IOException {
        Path directory = HuggingFaceHub.download(spec, "config.json").getParent();
        for (String file : FILES) {
            HuggingFaceHub.download(spec, file);
        }
        try {
            HuggingFaceHub.download(spec, "model.safetensors.index.json");
        } catch (FileNotFoundException e) {
            // A small checkpoint is one file.
            HuggingFaceHub.download(spec, "model.safetensors");
            return directory;
        }
        var shards = new TreeSet<String>();
        new tools.jackson.databind.ObjectMapper()
                .readTree(directory.resolve("model.safetensors.index.json").toFile())
                .path("weight_map").properties().forEach(e -> shards.add(e.getValue().asString()));
        for (String shard : shards) {
            HuggingFaceHub.download(spec, shard);
        }
        return directory;
    }

    private static String publicName(String spec) {
        Path directory = Path.of(spec);
        return Files.isDirectory(directory) && directory.getFileName() != null
                ? directory.getFileName().toString() : spec;
    }

    /**
     * Serves a model.
     *
     * @param model the model, which the service closes at shutdown.
     * @param id the name that requests use.
     */
    public void use(RerankModel model, String id) {
        this.model = model;
        this.modelId = id;
        this.createdAt = Instant.now().getEpochSecond();
        metrics.forEach(sink -> sink.bind(id, () -> config.maxPending() - places.availablePermits()));
    }

    /**
     * Returns the public name of the model.
     *
     * @return the name, or {@code "unknown"} without a model.
     */
    public String modelName() {
        return modelId;
    }

    /**
     * Returns the model.
     *
     * @return the model.
     * @throws ServiceUnavailableException if no model is loaded.
     */
    public RerankModel model() {
        RerankModel loaded = model;
        if (loaded == null) {
            throw new ServiceUnavailableException("No reranker is loaded");
        }
        return loaded;
    }

    /**
     * Scores documents, waiting for the model.
     *
     * @param query the query.
     * @param documents the documents.
     * @param options how to rank.
     * @return the scores.
     * @throws WebApplicationException with status 429 if too many requests are pending.
     * @throws IllegalArgumentException if the request exceeds a limit of the model.
     */
    public RerankModel.Ranking rank(String query, List<String> documents, RerankModel.Options options) {
        model();
        if (!places.tryAcquire()) {
            metrics.forEach(RerankMetrics::recordRejected);
            throw new WebApplicationException("Too many rerank requests; try again later", 429);
        }
        try {
            long start = System.nanoTime();
            RerankModel.Ranking ranking;
            turn.lock();
            try {
                // Shutdown may have closed the model while this request waited.
                ranking = model().rank(query, documents, options);
            } finally {
                turn.unlock();
            }
            long nanos = System.nanoTime() - start;
            for (RerankMetrics sink : metrics) {
                sink.recordRequest(documents.size(), ranking.inputTokens(), nanos);
            }
            return ranking;
        } finally {
            places.release();
        }
    }

    @Override
    public List<ModelObject> listOpenAiModels() {
        return findOpenAiModel(modelId, false).map(List::of).orElseGet(List::of);
    }

    @Override
    public Optional<ModelObject> findOpenAiModel(String id, boolean detailed) {
        if (model == null || !modelId.equals(id)) return Optional.empty();
        String owner = ModelSpecs.looksLikeHuggingFaceRepoId(id)
                ? ModelObject.ownedByFromHuggingFaceId(id) : ModelObject.UNKNOWN_OWNER;
        return Optional.of(ModelObject.of(id, createdAt, owner, ModelKind.RERANK));
    }

    /** Releases the model after the running request. */
    @PreDestroy
    void shutdown() {
        turn.lock();
        try {
            RerankModel loaded = model;
            model = null;
            if (loaded != null) loaded.close();
        } finally {
            turn.unlock();
        }
    }
}
