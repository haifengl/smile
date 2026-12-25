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
package smile.serve.asr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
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
import smile.asr.SpeechToTextModel;
import smile.asr.Transcription;
import smile.asr.TranscriptionOptions;
import smile.asr.audio.LogMelSpectrogram;
import smile.asr.model.whisper.WhisperModel;
import smile.serve.model.ModelKind;
import smile.serve.model.ModelObject;
import smile.serve.model.ModelSpecs;
import smile.serve.model.OpenAiModelContributor;
import smile.util.HuggingFaceHub;

/**
 * Holds the speech-to-text model and admits requests to it. The model is not
 * thread safe, so its users take turns: the streaming requests, and one thread
 * that transcribes the other requests. Those that arrive while the model is busy
 * are then transcribed together, up to {@code smile.asr.max-batch-size} chunks:
 * a lone request is not delayed, and under load the model does more at a time.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@ApplicationScoped
public class AsrService implements OpenAiModelContributor {
    private static final Logger logger = Logger.getLogger(AsrService.class);
    private static final List<String> FILES =
            List.of("generation_config.json", "tokenizer.json", "model.safetensors");

    private final AsrServiceConfig config;
    private final Semaphore turn = new Semaphore(1, true);
    private final Semaphore places;
    private final Queue<Job> waiting = new ConcurrentLinkedQueue<>();
    /** Released for every request that joins the queue. */
    private final Semaphore arrivals = new Semaphore(0);
    private volatile Thread batcher;
    private volatile SpeechToTextModel model;
    private volatile String modelId = "unknown";
    private volatile long createdAt;

    /**
     * Loads the configured model. A failure leaves the service up with
     * transcription unavailable, as for the chat model.
     *
     * @param config the configuration.
     */
    @Inject
    public AsrService(AsrServiceConfig config) {
        this.config = config;
        this.places = new Semaphore(config.maxPending());
        Optional<String> spec = config.model().filter(s -> !s.isBlank());
        if (spec.isEmpty()) return;

        try {
            use(load(spec.get().strip()), config.servedModelName().filter(s -> !s.isBlank())
                    .orElseGet(() -> publicName(spec.get().strip())));
        } catch (Exception ex) {
            logger.warnf(ex, "Failed to load speech-to-text model '%s'; transcription will return HTTP 503", spec.get());
        }
    }

    private SpeechToTextModel load(String spec) throws IOException {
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
            case "float16" -> cuda ? ScalarType.Half : ScalarType.Float;
            case "float32" -> ScalarType.Float;
            default -> throw new IllegalArgumentException("smile.asr.dtype must be float16 or float32");
        };
        logger.infof("Loading speech-to-text model from %s on %s in %s", directory, device, dtype);
        WhisperModel whisper = WhisperModel.load(directory, device, dtype);
        whisper.setMaxBatchSize(config.maxBatchSize());
        return whisper;
    }

    private static String publicName(String spec) {
        Path directory = Path.of(spec);
        return Files.isDirectory(directory) && directory.getFileName() != null
                ? directory.getFileName().toString() : spec;
    }

    /** Starts the thread that transcribes the waiting requests. */
    @PostConstruct
    void start() {
        batcher = Thread.ofPlatform().daemon().name("asr-batcher").start(this::transcribeWaiting);
    }

    private void transcribeWaiting() {
        try {
            while (true) {
                arrivals.acquire();
                arrivals.drainPermits();
                while (!waiting.isEmpty()) {
                    turn.acquireUninterruptibly();
                    try {
                        runBatch();
                    } finally {
                        turn.release();
                    }
                }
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
    public void use(SpeechToTextModel model, String id) {
        this.model = model;
        this.modelId = id;
        this.createdAt = Instant.now().getEpochSecond();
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
    public SpeechToTextModel model() {
        SpeechToTextModel loaded = model;
        if (loaded == null) {
            throw new ServiceUnavailableException("No speech-to-text model is loaded");
        }
        return loaded;
    }

    /**
     * Takes a place among the pending requests.
     *
     * @return the place, to be closed when the request is done.
     * @throws WebApplicationException with status 429 if there is none left.
     */
    public Place admit() {
        model();
        if (!places.tryAcquire()) {
            throw new WebApplicationException("Too many transcription requests; try again later", 429);
        }
        return new Place();
    }

    /** A request that has been admitted. */
    public final class Place implements AutoCloseable {
        private boolean closed;

        private Place() { }

        /**
         * Waits for the turn and runs on the model.
         *
         * @param <T> the type of the result.
         * @param work what to do with the model.
         * @return the result.
         */
        public <T> T run(Function<SpeechToTextModel, T> work) {
            turn.acquireUninterruptibly();
            try {
                return work.apply(model());
            } finally {
                turn.release();
            }
        }

        /**
         * Transcribes a recording, together with others that are waiting.
         *
         * @param pcm 16 kHz mono samples.
         * @param options the options.
         * @return the transcription.
         */
        public Transcription transcribe(float[] pcm, TranscriptionOptions options) {
            Job job = new Job(pcm, options, new CompletableFuture<>());
            waiting.add(job);
            arrivals.release();
            try {
                return job.result().join();
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException cause) throw cause;
                if (e.getCause() instanceof Error cause) throw cause;
                throw e;
            }
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                places.release();
            }
        }
    }

    private record Job(float[] pcm, TranscriptionOptions options, CompletableFuture<Transcription> result) { }

    /**
     * Transcribes the oldest waiting request and, in the room left in its batch,
     * others that fit: a short recording does not wait for all the long ones
     * ahead of it. Only the batching thread takes requests from the queue.
     */
    private void runBatch() {
        // The limit is on chunks: long recordings in one batch would hold up everybody until the last is done.
        List<Job> batch = new ArrayList<>();
        int chunks = 0;
        for (var queue = waiting.iterator(); queue.hasNext() && chunks < config.maxBatchSize(); ) {
            Job job = queue.next();
            int size = 1 + (job.pcm().length - 1) / LogMelSpectrogram.WINDOW_SAMPLES;
            if (batch.isEmpty() || chunks + size <= config.maxBatchSize()) {
                queue.remove();
                batch.add(job);
                chunks += size;
            }
        }
        if (batch.isEmpty()) return;

        try {
            var results = model().transcribe(batch.stream().map(Job::pcm).toList(),
                    batch.stream().map(Job::options).toList());
            for (int i = 0; i < batch.size(); i++) {
                batch.get(i).result().complete(results.get(i));
            }
        } catch (Throwable e) {
            // Every request of the batch must hear of it, or its thread waits forever.
            batch.forEach(job -> job.result().completeExceptionally(e));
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
        return Optional.of(ModelObject.of(id, createdAt, owner, ModelKind.ASR));
    }

    /** Releases the model. */
    @PreDestroy
    void shutdown() {
        if (batcher != null) batcher.interrupt();
        SpeechToTextModel loaded = model;
        model = null;
        if (loaded != null) {
            turn.acquireUninterruptibly();
            try {
                loaded.close();
            } finally {
                turn.release();
            }
        }
        for (Job job; (job = waiting.poll()) != null; ) {
            job.result().completeExceptionally(new ServiceUnavailableException("The server is shutting down"));
        }
    }
}
