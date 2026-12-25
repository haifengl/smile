/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.whisper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.zip.Deflater;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.SpeechToTextModel;
import smile.llm.Transcription;
import smile.llm.TranscriptionOptions;
import smile.llm.audio.AudioChunker;
import smile.llm.audio.LogMelSpectrogram;
import smile.llm.audio.WhisperEncoder;
import tools.jackson.databind.ObjectMapper;

/**
 * A Whisper model on one device, loaded from a checkpoint directory in the
 * Hugging Face layout. It decodes greedily. A recording over 30 seconds is cut
 * into chunks at quiet points, which are decoded in batches and joined; the
 * language, if not given, is detected on the first chunk. Such chunks are always
 * decoded with timestamps, as without them the model drops passages.
 *
 * <p>A greedy decode can get stuck repeating a phrase. {@link #transcribe} limits
 * the tokens of a chunk by its length, and decodes a chunk whose text compresses
 * unusually well again with some randomness, as OpenAI Whisper does. With a
 * listener, whose text cannot be taken back, only the limit applies.
 *
 * <p>Not thread safe.
 *
 * @author Haifeng Li
 */
public class WhisperModel implements SpeechToTextModel {
    /** The default of the largest number of chunks decoded together. */
    private static final int MAX_BATCH = 8;
    /** Text that compresses better than this is taken to be a repetition loop. */
    private static final double MAX_COMPRESSION_RATIO = 2.4;
    /** More tokens per second than anybody speaks, and some for the ends. */
    private static final int TOKENS_PER_SECOND = 16, EXTRA_TOKENS = 32;
    private final LogMelSpectrogram spectrogram;
    private final WhisperEncoder encoder;
    private final WhisperDecoder decoder;
    private final WhisperTokenizer tokenizer;
    private final WhisperGenerationConfig config;
    private int maxBatchSize = MAX_BATCH;
    /** How far before 30 seconds a long recording may be cut. */
    int chunkSearch = 5 * LogMelSpectrogram.SAMPLE_RATE;

    private WhisperModel(LogMelSpectrogram spectrogram, WhisperEncoder encoder, WhisperDecoder decoder,
                         WhisperTokenizer tokenizer, WhisperGenerationConfig config) {
        this.spectrogram = spectrogram;
        this.encoder = encoder;
        this.decoder = decoder;
        this.tokenizer = tokenizer;
        this.config = config;
    }

    /**
     * Loads {@code openai/whisper-large-v3} or a fine-tune of it.
     *
     * @param directory the directory with {@code model.safetensors}, {@code tokenizer.json}
     *                  and {@code generation_config.json}.
     * @param device the device to compute on.
     * @param dtype the type of the weights and activations.
     * @return the model.
     * @throws IOException if a file cannot be read.
     * @throws IllegalArgumentException if a weight is missing, unexpected or has the wrong shape.
     */
    public static WhisperModel load(Path directory, Device device, ScalarType dtype) throws IOException {
        String type = new ObjectMapper().readTree(directory.resolve("config.json").toFile())
                .path("model_type").asString("");
        if (!type.equals("whisper")) {
            throw new IllegalArgumentException("Not a Whisper checkpoint: model_type is '" + type + "'");
        }
        Path weights = directory.resolve("model.safetensors");
        var encoderConfig = WhisperEncoder.Config.largeV3();
        var tokenizer = WhisperTokenizer.load(directory.resolve("tokenizer.json"));
        var config = WhisperGenerationConfig.load(directory.resolve("generation_config.json"));
        var encoder = WhisperEncoder.load(weights, "model.encoder.", encoderConfig, device, dtype);
        var decoder = WhisperDecoder.load(weights, "model.decoder.", WhisperDecoder.Config.largeV3(), device, dtype);
        return new WhisperModel(new LogMelSpectrogram(encoderConfig.melBins(), device),
                encoder, decoder, tokenizer, config);
    }

    /**
     * Returns the tokenizer.
     *
     * @return the tokenizer.
     */
    public WhisperTokenizer tokenizer() {
        return tokenizer;
    }

    /**
     * Returns the generation config.
     *
     * @return the generation config.
     */
    public WhisperGenerationConfig config() {
        return config;
    }

    /**
     * Returns the decoder.
     *
     * @return the decoder.
     */
    WhisperDecoder decoder() {
        return decoder;
    }

    /**
     * A detected language.
     *
     * @param code the ISO 639 code.
     * @param probability its probability among all languages.
     */
    public record Language(String code, double probability) { }

    /**
     * Detects the language of the first 30 seconds of a recording.
     *
     * @param pcm 16 kHz mono samples.
     * @return the likeliest language.
     */
    public Language detectLanguage(float[] pcm) {
        validate(pcm);
        try (Tensor audio = encode(pcm, 0)) {
            return detectLanguages(audio)[0];
        }
    }

    /** Detects the language of each row of a batch of encoded windows. */
    Language[] detectLanguages(Tensor audio) {
        int batch = (int) audio.size(0);
        int[][] start = new int[batch][];
        Arrays.fill(start, new int[] {config.startOfTranscript()});
        float[] logits;
        try (var cache = decoder.newCache(audio);
             Tensor scores = decoder.forward(start, cache)) {
            logits = toArray(scores);
        }

        int vocabulary = logits.length / batch;
        Language[] languages = new Language[batch];
        for (int row = 0; row < batch; row++) {
            String best = null;
            double max = Double.NEGATIVE_INFINITY;
            for (Map.Entry<String, Integer> language : config.languages().entrySet()) {
                double logit = logits[row * vocabulary + language.getValue()];
                if (logit > max) {
                    max = logit;
                    best = language.getKey();
                }
            }
            double sum = 0;
            for (int id : config.languages().values()) {
                sum += Math.exp(logits[row * vocabulary + id] - max);
            }
            languages[row] = new Language(best, 1 / sum);
        }
        return languages;
    }

    /**
     * Encodes one window of audio.
     *
     * @param pcm 16 kHz mono samples.
     * @param offset the first sample of the window, which is padded with silence if the audio ends in it.
     * @return the encoder output of shape {@code [1, frames, width]}. The caller owns it.
     */
    public Tensor encode(float[] pcm, int offset) {
        try (Tensor features = spectrogram.apply(pcm, offset);
             Tensor batch = features.unsqueeze(0)) {
            return encoder.forward(batch);
        }
    }

    /**
     * Encodes windows of audio as a batch, each padded with silence to 30 seconds.
     *
     * @param windows 16 kHz mono samples, at most 30 seconds each.
     * @return the encoder output of shape {@code [windows, frames, width]}. The caller owns it.
     */
    Tensor encode(List<float[]> windows) {
        Tensor[] features = new Tensor[windows.size()];
        try {
            for (int i = 0; i < features.length; i++) {
                try (Tensor window = spectrogram.apply(windows.get(i), 0)) {
                    features[i] = window.unsqueeze(0);
                }
            }
            try (Tensor batch = Tensor.cat(0, features)) {
                return encoder.forward(batch);
            }
        } finally {
            for (Tensor feature : features) {
                if (feature != null) feature.close();
            }
        }
    }

    /**
     * Decodes a window greedily.
     *
     * @param audio the output of {@link #encode}.
     * @param start the tokens of {@link WhisperGenerationConfig#startTokens}; the output
     *              has timestamps unless they end with the token that turns them off.
     * @return the generated tokens, without the start tokens and the end of text.
     */
    public int[] decode(Tensor audio, int[] start) {
        return decode(audio, new int[][] {start}, null)[0];
    }

    /**
     * Decodes a batch of windows greedily.
     *
     * @param audio the encoder output of the windows.
     * @param start the start tokens of each window, of equal length.
     * @param listener receives each token of the first window, or null.
     * @return the generated tokens of each window.
     */
    int[][] decode(Tensor audio, int[][] start, IntConsumer listener) {
        int[] limits = new int[start.length];
        Arrays.fill(limits, Integer.MAX_VALUE);
        return decode(audio, start, listener, limits, 0, null);
    }

    /** As {@link #decode(Tensor, int[][], IntConsumer)}, with a limit of tokens per window and a temperature. */
    private int[][] decode(Tensor audio, int[][] start, IntConsumer listener, int[] limits,
                           double temperature, Random random) {
        int batch = start.length;
        if (audio.size(0) != batch) {
            throw new IllegalArgumentException("Expected the audio of " + batch + " windows");
        }
        int startLength = start[0].length;
        if (startLength == 0 || startLength >= config.maxLength()) {
            throw new IllegalArgumentException("Invalid number of start tokens: " + startLength);
        }

        WhisperSampler[] samplers = new WhisperSampler[batch];
        for (int row = 0; row < batch; row++) {
            samplers[row] = new WhisperSampler(config, start[row][startLength - 1] != config.noTimestamps());
        }
        int[][] generated = new int[batch][config.maxLength() - startLength];
        int[] length = new int[batch];
        boolean[] done = new boolean[batch];
        int active = batch;
        try (var cache = decoder.newCache(audio)) {
            int[][] input = start;
            for (int step = 0; step < config.maxLength() - startLength && active > 0; step++) {
                float[] logits;
                try (Tensor scores = decoder.forward(input, cache)) {
                    logits = toArray(scores);
                }
                int vocabulary = logits.length / batch;
                input = new int[batch][1];
                for (int row = 0; row < batch; row++) {
                    // A finished window stays in the batch and is fed the end of text.
                    input[row][0] = config.endOfText();
                    if (done[row]) continue;
                    float[] scores = batch == 1 ? logits
                            : Arrays.copyOfRange(logits, row * vocabulary, (row + 1) * vocabulary);
                    int token = samplers[row].next(scores, generated[row], length[row], temperature, random);
                    if (token == config.endOfText() || length[row] >= limits[row]) {
                        done[row] = true;
                        active--;
                    } else {
                        generated[row][length[row]++] = token;
                        input[row][0] = token;
                        if (row == 0 && listener != null) listener.accept(token);
                    }
                }
            }
        }

        int[][] tokens = new int[batch][];
        for (int row = 0; row < batch; row++) {
            tokens[row] = Arrays.copyOf(generated[row], length[row]);
        }
        return tokens;
    }

    /**
     * Sets how many chunks are decoded together. A larger batch is faster per
     * chunk and takes more memory, about 350 MB a chunk for large-v3 in float16.
     *
     * @param size the largest number of chunks of a batch.
     */
    public void setMaxBatchSize(int size) {
        if (size < 1) {
            throw new IllegalArgumentException("Invalid batch size: " + size);
        }
        maxBatchSize = size;
    }

    @Override
    public Transcription transcribe(float[] pcm, TranscriptionOptions options, Consumer<String> listener) {
        var recording = new Recording(pcm, options);
        if (listener == null) {
            run(List.of(recording), maxBatchSize, null);
        } else {
            // A listener gets the text in order, so the chunks are decoded one at a time.
            run(List.of(recording), 1, new TextStream(tokenizer, listener));
        }
        return recording.transcription();
    }

    @Override
    public List<Transcription> transcribe(List<float[]> recordings, List<TranscriptionOptions> options) {
        if (recordings.size() != options.size()) {
            throw new IllegalArgumentException("Every recording needs its options");
        }
        List<Recording> all = new ArrayList<>();
        for (int i = 0; i < recordings.size(); i++) {
            all.add(new Recording(recordings.get(i), options.get(i)));
        }
        run(all, maxBatchSize, null);
        return all.stream().map(Recording::transcription).toList();
    }

    /** A recording being transcribed. */
    private class Recording {
        final float[] pcm;
        final TranscriptionOptions options;
        final int[] prompt;
        final List<AudioChunker.Chunk> chunks;
        /** Whether to decode with timestamps, which long recordings always do. */
        final boolean timed;
        /** Given, or detected on the first chunk. */
        String language;
        final StringBuilder text = new StringBuilder();
        final List<Transcription.Segment> segments = new ArrayList<>();

        /** Checks the input, so that a bad recording fails before any work. */
        Recording(float[] pcm, TranscriptionOptions options) {
            validate(pcm);
            this.pcm = pcm;
            this.options = options;
            this.language = options.language();
            if (language != null) config.language(language);
            this.prompt = tokenizer.prompt(options.prompt(), config.maxPromptTokens());
            this.chunks = AudioChunker.split(pcm, LogMelSpectrogram.WINDOW_SAMPLES, chunkSearch);
            this.timed = options.timestamps() || chunks.size() > 1;
        }

        /** The number of start tokens, which the rows of a batch must share. */
        int startLength() {
            return prompt.length + (timed ? 3 : 4);
        }

        /** Takes the tokens of the next chunk. */
        void add(AudioChunker.Chunk chunk, int[] tokens) {
            text.append(tokenizer.decode(tokens));
            if (options.timestamps()) {
                double offset = (double) chunk.offset() / LogMelSpectrogram.SAMPLE_RATE;
                double duration = (double) chunk.length() / LogMelSpectrogram.SAMPLE_RATE;
                segments.addAll(WhisperSegments.parse(tokens, tokenizer, offset, duration));
            }
        }

        Transcription transcription() {
            return new Transcription(text.toString().strip(), language,
                    (double) pcm.length / LogMelSpectrogram.SAMPLE_RATE, List.copyOf(segments));
        }
    }

    private record Job(Recording recording, AudioChunker.Chunk chunk) { }

    /** Decodes the chunks of recordings in batches. */
    private void run(List<Recording> recordings, int batchSize, TextStream stream) {
        // Recordings with start tokens of the same length follow each other, to share batches.
        // The chunks of each stay in order, so the first one is there to detect the language.
        List<Job> jobs = recordings.stream()
                .sorted(Comparator.comparingInt(Recording::startLength))
                .flatMap(r -> r.chunks.stream().map(c -> new Job(r, c)))
                .toList();
        for (int from = 0, to; from < jobs.size(); from = to) {
            int length = jobs.get(from).recording().startLength();
            to = from + 1;
            while (to < jobs.size() && to - from < batchSize && jobs.get(to).recording().startLength() == length) {
                to++;
            }
            run(jobs.subList(from, to), stream);
        }
    }

    /** Decodes one batch. */
    private void run(List<Job> batch, TextStream stream) {
        List<float[]> windows = batch.stream()
                .map(j -> Arrays.copyOfRange(j.recording().pcm,
                        j.chunk().offset(), j.chunk().offset() + j.chunk().length()))
                .toList();
        int[][] tokens;
        try (Tensor audio = encode(windows)) {
            if (batch.stream().anyMatch(j -> j.recording().language == null)) {
                Language[] detected = detectLanguages(audio);
                for (int i = 0; i < detected.length; i++) {
                    Recording recording = batch.get(i).recording();
                    if (recording.language == null) recording.language = detected[i].code();
                }
            }
            int[][] start = batch.stream()
                    .map(j -> config.startTokens(j.recording().language, WhisperGenerationConfig.Task.TRANSCRIBE,
                            j.recording().timed, j.recording().prompt))
                    .toArray(int[][]::new);
            int[] limits = batch.stream().mapToInt(j -> tokenLimit(j.chunk().length())).toArray();
            tokens = decode(audio, start, stream, limits, 0, null);
            if (stream == null) {
                for (int i = 0; i < tokens.length; i++) {
                    if (isRepetitive(tokenizer.decode(tokens[i]))) {
                        tokens[i] = retry(audio, i, start[i], limits[i]);
                    }
                }
            }
        }
        if (stream != null) stream.flush();
        for (int i = 0; i < tokens.length; i++) {
            batch.get(i).recording().add(batch.get(i).chunk(), tokens[i]);
        }
    }

    /** Decodes a window again with rising temperature until it does not repeat itself. */
    private int[] retry(Tensor audio, int row, int[] start, int limit) {
        // A fixed seed, so that the same audio gives the same text.
        Random random = new Random(start.length);
        int[] tokens = null;
        try (Tensor window = audio.narrow(0, row, 1)) {
            for (int step = 1; step <= 5; step++) {
                tokens = decode(window, new int[][] {start}, null, new int[] {limit}, step / 5.0, random)[0];
                if (!isRepetitive(tokenizer.decode(tokens))) break;
            }
        }
        return tokens;
    }

    /** Returns the largest number of tokens of a chunk of so many samples. */
    static int tokenLimit(int samples) {
        return EXTRA_TOKENS + TOKENS_PER_SECOND * (1 + (samples - 1) / LogMelSpectrogram.SAMPLE_RATE);
    }

    /** Returns whether a text repeats itself too much to be speech. */
    static boolean isRepetitive(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0) return false;
        Deflater deflater = new Deflater();
        try {
            deflater.setInput(bytes);
            deflater.finish();
            byte[] buffer = new byte[1024];
            int compressed = 0;
            while (!deflater.finished()) {
                compressed += deflater.deflate(buffer);
            }
            return (double) bytes.length / compressed > MAX_COMPRESSION_RATIO;
        } finally {
            deflater.end();
        }
    }

    @Override
    public Set<String> languages() {
        return config.languages().keySet();
    }

    private static void validate(float[] pcm) {
        if (pcm.length == 0) {
            throw new IllegalArgumentException("The audio is empty");
        }
        for (float sample : pcm) {
            if (!Float.isFinite(sample)) {
                throw new IllegalArgumentException("The audio has samples that are not finite");
            }
        }
    }

    /** Copies a tensor to the host. */
    static float[] toArray(Tensor tensor) {
        try (Tensor floats = tensor.to(ScalarType.Float);
             Tensor host = floats.to(Device.CPU())) {
            return host.floatArray();
        }
    }

    /** Releases the spectrogram. The weights are released with the garbage collection of the layers. */
    @Override
    public void close() {
        spectrogram.close();
    }
}
