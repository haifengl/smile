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
package smile.serve.embedding;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.Semaphore;
import io.quarkus.arc.All;
import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.WebApplicationException;
import org.jboss.logging.Logger;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.embedding.EmbeddingModel;
import smile.embedding.model.gemma.EmbeddingGemma2;
import smile.serve.model.ModelKind;
import smile.serve.model.ModelObject;
import smile.serve.model.ModelSpecs;
import smile.serve.model.OpenAiModelContributor;
import smile.util.HuggingFaceHub;

/**
 * Holds the embedding model and runs requests on it. One thread uses the model.
 * Each round it takes inputs of the waiting requests up to
 * {@code smile.embedding.max-batch-tokens}, the oldest request first; an
 * unfinished request then goes to the back, so that a short request does not
 * wait for a long one.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@ApplicationScoped
public class EmbeddingService implements OpenAiModelContributor {
    private static final Logger logger = Logger.getLogger(EmbeddingService.class);
    private static final List<String> FILES =
            List.of("tokenizer.json", "model.safetensors", "config_sentence_transformers.json");

    private final EmbeddingServiceConfig config;
    private final List<EmbeddingMetrics> metrics;
    private final Semaphore places;
    private final LinkedBlockingDeque<Job> waiting = new LinkedBlockingDeque<>();
    private volatile Thread batcher;
    private volatile boolean stopped;
    private volatile EmbeddingModel model;
    private volatile String modelId = "unknown";
    private volatile long createdAt;

    /**
     * Loads the configured model. A failure leaves the service up with
     * embeddings unavailable, as for the chat model.
     *
     * @param config the configuration.
     * @param metrics the metric sinks.
     */
    @Inject
    public EmbeddingService(EmbeddingServiceConfig config, @All List<EmbeddingMetrics> metrics) {
        this.config = config;
        this.metrics = metrics;
        this.places = new Semaphore(config.maxPending());
        Optional<String> spec = config.model().filter(s -> !s.isBlank());
        if (spec.isEmpty()) return;

        try {
            use(load(spec.get().strip()), config.servedModelName().filter(s -> !s.isBlank())
                    .orElseGet(() -> publicName(spec.get().strip())));
        } catch (Exception ex) {
            logger.warnf(ex, "Failed to load embedding model '%s'; embeddings will return HTTP 503", spec.get());
        }
    }

    private EmbeddingModel load(String spec) throws IOException {
        Path directory = Path.of(spec);
        if (!Files.isDirectory(directory) && ModelSpecs.looksLikeHuggingFaceRepoId(spec)) {
            directory = HuggingFaceHub.download(spec, "config.json").getParent();
            for (String file : FILES) {
                HuggingFaceHub.download(spec, file);
            }
        }

        boolean cuda = Device.preferredDevice().isCUDA();
        Device device = cuda ? Device.CUDA((byte) config.device()) : Device.CPU();
        ScalarType dtype = switch (config.dtype()) {
            case "bfloat16" -> cuda ? ScalarType.BFloat16 : ScalarType.Float;
            case "float32" -> ScalarType.Float;
            default -> throw new IllegalArgumentException("smile.embedding.dtype must be bfloat16 or float32");
        };
        logger.infof("Loading embedding model from %s on %s in %s", directory, device, dtype);
        EmbeddingGemma2 gemma = EmbeddingGemma2.load(directory, device, dtype);
        gemma.setMaxBatchTokens(config.maxBatchTokens());
        return gemma;
    }

    private static String publicName(String spec) {
        Path directory = Path.of(spec);
        return Files.isDirectory(directory) && directory.getFileName() != null
                ? directory.getFileName().toString() : spec;
    }

    /** Starts the thread that runs the model. */
    @PostConstruct
    void start() {
        batcher = Thread.ofPlatform().daemon().name("embedding-batcher").start(this::embedWaiting);
    }

    private void embedWaiting() {
        try {
            while (!stopped) {
                runRound(waiting.takeFirst());
            }
        } catch (InterruptedException e) {
            // shutdown
        }
    }

    /**
     * Serves a model.
     *
     * @param model the model, which the service closes at shutdown.
     * @param id the name that requests use.
     */
    public void use(EmbeddingModel model, String id) {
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
    public EmbeddingModel model() {
        EmbeddingModel loaded = model;
        if (loaded == null) {
            throw new ServiceUnavailableException("No embedding model is loaded");
        }
        return loaded;
    }

    /**
     * Returns the token limit of one input.
     *
     * @return the smaller of the configured and the model's limit.
     */
    public int maxInputTokens() {
        return Math.min(config.maxInputTokens(), model().maxInputTokens());
    }

    /** A request: its inputs, and the vectors made so far. */
    private static final class Job {
        final int[][] inputs;
        final float[][] vectors;
        final CompletableFuture<float[][]> result = new CompletableFuture<>();
        /** The first input without a vector. Only the batching thread uses it. */
        int next;

        Job(int[][] inputs) {
            this.inputs = inputs;
            this.vectors = new float[inputs.length][];
        }
    }

    /** The inputs {@code [from, to)} of a job in a round. */
    private record Slice(Job job, int from, int to) { }

    /**
     * Embeds token inputs, waiting for the model.
     *
     * @param inputs the token ids of each input.
     * @return a vector for each input.
     * @throws WebApplicationException with status 429 if too many requests are pending.
     */
    public float[][] embed(int[][] inputs) {
        model();
        if (!places.tryAcquire()) {
            metrics.forEach(EmbeddingMetrics::recordRejected);
            throw new WebApplicationException("Too many embedding requests; try again later", 429);
        }
        try {
            long start = System.nanoTime();
            Job job = new Job(inputs);
            waiting.addLast(job);
            // The batching thread may have stopped before it saw the job.
            if (stopped && waiting.remove(job)) {
                throw new ServiceUnavailableException("The server is shutting down");
            }
            float[][] vectors = job.result.join();
            long nanos = System.nanoTime() - start;
            int tokens = 0;
            for (int[] input : inputs) {
                tokens += input.length;
            }
            for (EmbeddingMetrics sink : metrics) {
                sink.recordRequest(inputs.length, tokens, nanos);
            }
            return vectors;
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw e;
        } finally {
            places.release();
        }
    }

    /** Takes inputs from the first job and, while there is room, from the next ones. */
    private void runRound(Job first) {
        List<Slice> round = new ArrayList<>();
        List<int[]> inputs = new ArrayList<>();
        long tokens = 0;
        for (Job job = first; job != null; job = waiting.pollFirst()) {
            int from = job.next;
            int to = from;
            while (to < job.inputs.length
                    && (inputs.isEmpty() || tokens + job.inputs[to].length <= config.maxBatchTokens())) {
                tokens += job.inputs[to].length;
                inputs.add(job.inputs[to++]);
            }
            if (to == from) {
                // No room: it stays first for the next round.
                waiting.addFirst(job);
                break;
            }
            job.next = to;
            round.add(new Slice(job, from, to));
            if (to < job.inputs.length) break;
        }

        try {
            float[][] vectors = model().embed(inputs.toArray(int[][]::new));
            int i = 0;
            for (Slice slice : round) {
                Job job = slice.job();
                for (int j = slice.from(); j < slice.to(); j++) {
                    job.vectors[j] = vectors[i++];
                }
                if (job.next == job.inputs.length) {
                    job.result.complete(job.vectors);
                } else {
                    // Behind those that arrived meanwhile.
                    waiting.addLast(job);
                }
            }
        } catch (Throwable e) {
            // Every request of the round must hear of it, or its thread waits forever.
            round.forEach(slice -> slice.job().result.completeExceptionally(e));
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
        return Optional.of(ModelObject.of(id, createdAt, owner, ModelKind.EMBEDDING));
    }

    /** Releases the model. */
    @PreDestroy
    void shutdown() {
        stopped = true;
        if (batcher != null) {
            batcher.interrupt();
            try {
                // A running round finishes before the model is closed.
                batcher.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        for (Job job; (job = waiting.pollFirst()) != null; ) {
            job.result.completeExceptionally(new ServiceUnavailableException("The server is shutting down"));
        }
        EmbeddingModel loaded = model;
        model = null;
        if (loaded != null) loaded.close();
    }
}
