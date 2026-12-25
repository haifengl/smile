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
package smile.serve.decision;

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
import smile.decision.DecisionModel;
import smile.decision.Question;
import smile.decision.model.nemotron.NemotronDecision;
import smile.deep.tensor.Device;
import smile.serve.model.ModelKind;
import smile.serve.model.ModelObject;
import smile.serve.model.ModelSpecs;
import smile.serve.model.OpenAiModelContributor;
import smile.util.HuggingFaceHub;

/**
 * Holds the decision model and runs requests on it, one at a time in the order
 * of arrival. The reads of a request share forward passes.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@ApplicationScoped
public class DecisionService implements OpenAiModelContributor {
    private static final Logger logger = Logger.getLogger(DecisionService.class);
    private static final List<String> FILES = List.of("decision.json", "decision_template.jinja",
            "tokenizer.json", "tokenizer_config.json", "model.safetensors.index.json");

    private final DecisionServiceConfig config;
    private final List<DecisionMetrics> metrics;
    private final Semaphore places;
    private final ReentrantLock turn = new ReentrantLock(true);
    private final DecisionModel.Layout layout;
    private volatile DecisionModel model;
    private volatile String modelId = "unknown";
    private volatile long createdAt;

    /**
     * Loads the configured model. A failure leaves the service up with
     * decisions unavailable, as for the chat model.
     *
     * @param config the configuration.
     * @param metrics the metric sinks.
     */
    @Inject
    public DecisionService(DecisionServiceConfig config, @All List<DecisionMetrics> metrics) {
        this.config = config;
        this.metrics = metrics;
        this.places = new Semaphore(config.maxPending());
        this.layout = DecisionModel.Layout.of(config.attentionLayout());
        Optional<String> spec = config.model().filter(s -> !s.isBlank());
        if (spec.isEmpty()) return;

        try {
            use(load(spec.get().strip()), config.servedModelName().filter(s -> !s.isBlank())
                    .orElseGet(() -> publicName(spec.get().strip())));
        } catch (Exception ex) {
            logger.warnf(ex, "Failed to load decision model '%s'; decisions will return HTTP 503", spec.get());
        }
    }

    private DecisionModel load(String spec) throws IOException {
        Path directory = Path.of(spec);
        if (!Files.isDirectory(directory) && ModelSpecs.looksLikeHuggingFaceRepoId(spec)) {
            directory = download(spec);
        }
        Device device = Device.preferredDevice().isCUDA() ? Device.CUDA((byte) config.device()) : Device.CPU();
        logger.infof("Loading decision model from %s on %s", directory, device);
        NemotronDecision decision = NemotronDecision.load(directory, device);
        decision.setMaxInputTokens(Math.min(config.maxInputTokens(), decision.maxInputTokens()));
        decision.setMaxRequestTokens(config.maxRequestTokens());
        decision.setMaxBatchTokens(config.maxBatchTokens());
        return decision;
    }

    private static Path download(String spec) throws IOException {
        Path directory = HuggingFaceHub.download(spec, "config.json").getParent();
        for (String file : FILES) {
            HuggingFaceHub.download(spec, file);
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
    public void use(DecisionModel model, String id) {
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
     * Returns the layout of a request that names none.
     *
     * @return the layout.
     */
    public DecisionModel.Layout defaultLayout() {
        return layout;
    }

    /**
     * Returns the model.
     *
     * @return the model.
     * @throws ServiceUnavailableException if no model is loaded.
     */
    public DecisionModel model() {
        DecisionModel loaded = model;
        if (loaded == null) {
            throw new ServiceUnavailableException("No decision model is loaded");
        }
        return loaded;
    }

    /**
     * Answers a request, waiting for the model.
     *
     * @param state the state.
     * @param questions the questions.
     * @param layout how the questions share the attention.
     * @return the answers.
     * @throws WebApplicationException with status 429 if too many requests are pending.
     * @throws IllegalArgumentException if the request exceeds a limit of the model.
     */
    public DecisionModel.Decision decide(Object state, List<Question> questions, DecisionModel.Layout layout) {
        model();
        if (!places.tryAcquire()) {
            metrics.forEach(DecisionMetrics::recordRejected);
            throw new WebApplicationException("Too many decision requests; try again later", 429);
        }
        try {
            long start = System.nanoTime();
            DecisionModel.Decision decision;
            turn.lock();
            try {
                // Shutdown may have closed the model while this request waited.
                decision = model().decide(state, questions, layout);
            } finally {
                turn.unlock();
            }
            long nanos = System.nanoTime() - start;
            for (DecisionMetrics sink : metrics) {
                sink.recordRequest(questions.size(), decision.reads(), decision.inputTokens(), nanos);
            }
            return decision;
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
        return Optional.of(ModelObject.of(id, createdAt, owner, ModelKind.DECISION));
    }

    /** Releases the model after the running request. */
    @PreDestroy
    void shutdown() {
        turn.lock();
        try {
            DecisionModel loaded = model;
            model = null;
            if (loaded != null) loaded.close();
        } finally {
            turn.unlock();
        }
    }
}
