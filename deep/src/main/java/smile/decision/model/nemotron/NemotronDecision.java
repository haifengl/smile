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
package smile.decision.model.nemotron;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import smile.decision.Answer;
import smile.decision.DecisionModel;
import smile.decision.Question;
import smile.deep.tensor.Device;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code nvidia/NVIDIA-Nemotron-3.5-Decision-8B-BF16}: a bidirectional encoder
 * that answers each question from the scores of a few label tokens at a readout
 * token. It runs in bfloat16 on one device. {@link #decide} is synchronized.
 *
 * @author Haifeng Li
 */
public class NemotronDecision implements DecisionModel {
    /** The architecture name in {@code config.json}. */
    public static final String ARCHITECTURE = "NemotronForDecision";

    /** The settings of {@code decision.json}. */
    private record Settings(Map<Question.Type, List<String>> labels, Map<Question.Type, Double> temperature,
                            int maxQuestions, int maxCandidates, int maxInputTokens, int readout, int separator) {
    }

    /**
     * One read: the state followed by one or more questions.
     *
     * @param ids the tokens.
     * @param positions the position of each token.
     * @param state the length of the state if the questions share it, or 0.
     * @param marks the number of tokens through the readout token of each question.
     * @param questions the indices of the questions.
     */
    record Read(int[] ids, int[] positions, int state, int[] marks, List<Integer> questions) {
    }

    private final String name;
    private final Settings settings;
    private final NemotronPrompt prompt;
    private final NemotronEncoder encoder;
    private final Map<Question.Type, int[]> labelIds = new java.util.EnumMap<>(Question.Type.class);
    private int maxInputTokens;
    private int maxRequestTokens = Integer.MAX_VALUE;
    /** The tokens of a forward pass, unless one read is longer. */
    private int maxBatchTokens = 32768;

    private NemotronDecision(String name, Settings settings, NemotronPrompt prompt, NemotronEncoder encoder) {
        this.name = name;
        this.settings = settings;
        this.prompt = prompt;
        this.encoder = encoder;
        this.maxInputTokens = settings.maxInputTokens();
        settings.labels().forEach((type, labels) ->
                labelIds.put(type, labels.stream().mapToInt(prompt::label).toArray()));
    }

    /**
     * Returns whether a directory holds a decision checkpoint of this model.
     *
     * @param directory the checkpoint directory.
     * @return true if it does.
     */
    public static boolean isCheckpoint(Path directory) {
        Path config = directory.resolve("config.json");
        if (!Files.isRegularFile(config) || !Files.isRegularFile(directory.resolve("decision.json"))) {
            return false;
        }
        for (JsonNode architecture : new ObjectMapper().readTree(config.toFile()).path("architectures")) {
            if (ARCHITECTURE.equals(architecture.asString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Loads a checkpoint.
     *
     * @param directory the checkpoint directory.
     * @param device the device to compute on.
     * @return the model.
     * @throws IOException if a file cannot be read or is not supported.
     * @throws IllegalArgumentException if a weight is missing, unexpected or has the wrong shape.
     */
    public static NemotronDecision load(Path directory, Device device) throws IOException {
        if (!isCheckpoint(directory)) {
            throw new IOException("Not a " + ARCHITECTURE + " checkpoint: " + directory);
        }
        NemotronEncoder.Config config = config(new ObjectMapper().readTree(directory.resolve("config.json").toFile()));
        NemotronDecision model = tokenizerOnly(directory);
        return new NemotronDecision(model.name, model.settings, model.prompt,
                NemotronEncoder.load(directory, config, device));
    }

    /** Loads the settings and the tokenizer without the weights: the model can cut reads but not run them. */
    static NemotronDecision tokenizerOnly(Path directory) throws IOException {
        Settings settings = settings(new ObjectMapper().readTree(directory.resolve("decision.json").toFile()));
        NemotronPrompt prompt = NemotronPrompt.load(directory, settings.separator());
        String name = directory.toAbsolutePath().normalize().getFileName().toString();
        return new NemotronDecision(name, settings, prompt, null);
    }

    /** Returns the label tokens of the options of a question. */
    int[] candidates(Question question) {
        return java.util.Arrays.copyOf(labelIds.get(question.type()), question.options().size());
    }

    private static Settings settings(JsonNode root) throws IOException {
        Map<Question.Type, List<String>> labels = new java.util.EnumMap<>(Question.Type.class);
        Map<Question.Type, Double> temperature = new java.util.EnumMap<>(Question.Type.class);
        for (Question.Type type : Question.Type.values()) {
            List<String> codes = new ArrayList<>();
            root.path("labels").path(type.value()).forEach(code -> codes.add(code.asString()));
            if (codes.isEmpty()) {
                throw new IOException("decision.json has no labels for " + type.value());
            }
            labels.put(type, List.copyOf(codes));
            temperature.put(type, root.path("temperature").path(type.value()).asDouble(1.0));
        }
        return new Settings(labels, temperature, root.path("max_questions").asInt(),
                root.path("max_candidates_per_read").asInt(), root.path("max_input_tokens").asInt(),
                root.path("readout_token_id").asInt(), root.path("state_end_token_id").asInt());
    }

    private static NemotronEncoder.Config config(JsonNode root) throws IOException {
        JsonNode rope = root.path("rope_parameters");
        if (!"yarn".equals(rope.path("rope_type").asString()) || !"silu".equals(root.path("hidden_act").asString())
                || rope.path("mscale").asDouble() != rope.path("mscale_all_dim").asDouble()) {
            throw new IOException("Unsupported config.json of a " + ARCHITECTURE + " checkpoint");
        }
        return new NemotronEncoder.Config(root.path("vocab_size").asInt(), root.path("hidden_size").asInt(),
                root.path("num_attention_heads").asInt(), root.path("num_key_value_heads").asInt(),
                root.path("head_dim").asInt(), root.path("intermediate_size").asInt(),
                root.path("num_hidden_layers").asInt(), root.path("rms_norm_eps").asDouble(),
                rope.path("rope_theta").asDouble(), rope.path("factor").asDouble(),
                rope.path("original_max_position_embeddings").asInt(), rope.path("beta_fast").asDouble(),
                rope.path("beta_slow").asDouble(), rope.path("llama_4_scaling_beta").asDouble());
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int maxInputTokens() {
        return maxInputTokens;
    }

    @Override
    public void setMaxInputTokens(int tokens) {
        if (tokens <= 0 || tokens > settings.maxInputTokens()) {
            throw new IllegalArgumentException("The read limit must be 1 to " + settings.maxInputTokens()
                    + ", not " + tokens);
        }
        maxInputTokens = tokens;
    }

    @Override
    public void setMaxRequestTokens(int tokens) {
        if (tokens <= 0) {
            throw new IllegalArgumentException("Invalid request token limit " + tokens);
        }
        maxRequestTokens = tokens;
    }

    /**
     * Sets the token budget of a forward pass. Reads share a pass while their
     * tokens stay within it; one longer read runs alone.
     *
     * @param tokens the budget.
     */
    public void setMaxBatchTokens(int tokens) {
        if (tokens <= 0) {
            throw new IllegalArgumentException("Invalid token budget " + tokens);
        }
        maxBatchTokens = tokens;
    }

    @Override
    public synchronized Decision decide(Object state, List<Question> questions, Layout layout) {
        List<Read> reads = reads(state, questions, layout);
        float[][] logits = logits(questions, reads);
        Map<String, Answer> answers = new LinkedHashMap<>();
        for (int i = 0; i < questions.size(); i++) {
            Question question = questions.get(i);
            answers.put(question.name(), Answer.of(question,
                    softmax(logits[i], settings.temperature().get(question.type()))));
        }
        return new Decision(answers, reads.stream().mapToInt(r -> r.ids().length).sum(), reads.size());
    }

    /** Tokenizes a request and cuts it into reads. */
    List<Read> reads(Object state, List<Question> questions, Layout layout) {
        if (questions.isEmpty() || questions.size() > settings.maxQuestions()) {
            throw new IllegalArgumentException("A request must have 1 to " + settings.maxQuestions() + " questions");
        }
        Set<String> names = new HashSet<>();
        for (Question question : questions) {
            if (!names.add(question.name())) {
                throw new IllegalArgumentException("Duplicate question: " + question.name());
            }
            int limit = settings.labels().get(question.type()).size();
            if (question.options().size() > limit) {
                throw new IllegalArgumentException(question.name() + ": at most " + limit + " options are supported");
            }
        }

        int[] head = prompt.state(state);
        List<int[]> tails = new ArrayList<>(questions.size());
        for (Question question : questions) {
            int[] tail = prompt.question(question, settings.labels().get(question.type()));
            if (head.length + tail.length > maxInputTokens) {
                throw new IllegalArgumentException(question.name() + ": " + (head.length + tail.length)
                        + " tokens exceed the limit of " + maxInputTokens + " of a read");
            }
            tails.add(tail);
        }

        boolean shared = layout == Layout.STATE_SEES_NO_QUESTIONS;
        List<Read> reads = new ArrayList<>();
        for (int first = 0; first < questions.size();) {
            // A shared read takes the next questions while its tokens and options stay within the limits.
            int end = first + 1;
            long length = head.length + tails.get(first).length;
            int options = questions.get(first).options().size();
            while (shared && end < questions.size() && length + tails.get(end).length <= maxInputTokens
                    && options + questions.get(end).options().size() <= settings.maxCandidates()) {
                length += tails.get(end).length;
                options += questions.get(end).options().size();
                end++;
            }
            reads.add(read(head, tails, first, end, shared));
            first = end;
        }
        long total = reads.stream().mapToLong(r -> r.ids().length).sum();
        if (total > maxRequestTokens) {
            throw new IllegalArgumentException("The request has " + total + " tokens, above the limit of "
                    + maxRequestTokens + "; ask fewer questions or shorten the state");
        }
        return reads;
    }

    private static Read read(int[] head, List<int[]> tails, int first, int end, boolean shared) {
        int length = head.length;
        for (int i = first; i < end; i++) {
            length += tails.get(i).length;
        }
        int[] ids = java.util.Arrays.copyOf(head, length);
        int[] positions = new int[length];
        java.util.Arrays.setAll(positions, i -> i);
        int[] marks = new int[end - first];
        List<Integer> questions = new ArrayList<>(end - first);
        int offset = head.length;
        for (int i = first; i < end; i++) {
            int[] tail = tails.get(i);
            System.arraycopy(tail, 0, ids, offset, tail.length);
            // Each question of a shared read starts at the position after the state.
            for (int j = 0; j < tail.length; j++) {
                positions[offset + j] = shared ? head.length + j : offset + j;
            }
            offset += tail.length;
            marks[i - first] = offset;
            questions.add(i);
        }
        return new Read(ids, positions, shared ? head.length : 0, marks, questions);
    }

    /** Returns the label logits of each question, running the reads in passes within the token budget. */
    float[][] logits(List<Question> questions, List<Read> reads) {
        float[][] logits = new float[questions.size()][];
        for (int start = 0; start < reads.size();) {
            int end = start + 1;
            long tokens = reads.get(start).ids().length;
            while (end < reads.size() && tokens + reads.get(end).ids().length <= maxBatchTokens) {
                tokens += reads.get(end++).ids().length;
            }
            forward(questions, reads.subList(start, end), (int) tokens, logits);
            start = end;
        }
        return logits;
    }

    private void forward(List<Question> questions, List<Read> reads, int rows, float[][] logits) {
        int[] ids = new int[rows];
        int[] positions = new int[rows];
        List<NemotronEncoder.Span> spans = new ArrayList<>();
        List<Integer> marks = new ArrayList<>();
        List<int[]> labels = new ArrayList<>();
        List<Integer> asked = new ArrayList<>();
        int offset = 0;
        for (Read read : reads) {
            int length = read.ids().length;
            System.arraycopy(read.ids(), 0, ids, offset, length);
            System.arraycopy(read.positions(), 0, positions, offset, length);
            if (read.state() == 0) {
                spans.add(new NemotronEncoder.Span(offset, length, new int[][] {{offset, length}}));
            } else {
                int[] state = {offset, read.state()};
                spans.add(new NemotronEncoder.Span(offset, read.state(), new int[][] {state}));
                int start = read.state();
                for (int mark : read.marks()) {
                    spans.add(new NemotronEncoder.Span(offset + start, mark - start,
                            new int[][] {state, {offset + start, mark - start}}));
                    start = mark;
                }
            }
            for (int i = 0; i < read.marks().length; i++) {
                int question = read.questions().get(i);
                int row = offset + read.marks()[i] - 1;
                if (ids[row] != settings.readout()) {
                    throw new IllegalStateException("A question does not end with the readout token");
                }
                Question q = questions.get(question);
                marks.add(row);
                labels.add(candidates(q));
                asked.add(question);
            }
            offset += length;
        }
        float[][] scores = encoder.forward(ids, positions, spans,
                marks.stream().mapToInt(Integer::intValue).toArray(), labels.toArray(int[][]::new));
        for (int i = 0; i < scores.length; i++) {
            logits[asked.get(i)] = scores[i];
        }
    }

    private static double[] softmax(float[] logits, double temperature) {
        double max = Double.NEGATIVE_INFINITY;
        for (float logit : logits) {
            max = Math.max(max, logit / temperature);
        }
        double[] p = new double[logits.length];
        double sum = 0;
        for (int i = 0; i < p.length; i++) {
            p[i] = Math.exp(logits[i] / temperature - max);
            sum += p[i];
        }
        for (int i = 0; i < p.length; i++) {
            p[i] /= sum;
        }
        return p;
    }

    @Override
    public void close() {
        if (encoder != null) {
            encoder.close();
        }
    }
}
