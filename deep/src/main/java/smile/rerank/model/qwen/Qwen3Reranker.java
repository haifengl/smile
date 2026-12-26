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
package smile.rerank.model.qwen;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import smile.deep.tensor.Device;
import smile.rerank.RerankModel;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * {@code Qwen/Qwen3-Reranker-0.6B}, {@code 4B} and {@code 8B}: cross-encoders
 * that read a query with one document at a time and score it by how much more
 * likely the next token is "yes" than "no". It runs in bfloat16 on one device.
 * {@link #rank} is synchronized.
 *
 * @author Haifeng Li
 */
public class Qwen3Reranker implements RerankModel {
    /** The file that marks a reranker: {@code config.json} is that of a chat model. */
    public static final String LOGIT_SCORE = "1_LogitScore/config.json";

    private final String name;
    private final RerankPrompt prompt;
    private final Qwen3Encoder encoder;
    /** The positions of the model. */
    private final int positions;
    private int maxInputTokens;
    private long maxRequestTokens = Long.MAX_VALUE;
    /** The padded tokens of a forward pass, unless one read is longer. */
    private int maxBatchTokens = 16384;

    private Qwen3Reranker(String name, RerankPrompt prompt, Qwen3Encoder encoder, int positions) {
        this.name = name;
        this.prompt = prompt;
        this.encoder = encoder;
        this.positions = positions;
        // The limit of the reference code.
        this.maxInputTokens = Math.min(8192, positions);
    }

    /**
     * Returns whether a directory holds a checkpoint of this model.
     *
     * @param directory the checkpoint directory.
     * @return true if it does.
     */
    public static boolean isCheckpoint(Path directory) {
        Path config = directory.resolve("config.json");
        if (!Files.isRegularFile(config) || !Files.isRegularFile(directory.resolve(LOGIT_SCORE))) {
            return false;
        }
        for (JsonNode architecture : new ObjectMapper().readTree(config.toFile()).path("architectures")) {
            if ("Qwen3ForCausalLM".equals(architecture.asString())) {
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
    public static Qwen3Reranker load(Path directory, Device device) throws IOException {
        if (!isCheckpoint(directory)) {
            throw new IOException("Not a Qwen3-Reranker checkpoint: " + directory);
        }
        var mapper = new ObjectMapper();
        JsonNode config = mapper.readTree(directory.resolve("config.json").toFile());
        JsonNode score = mapper.readTree(directory.resolve(LOGIT_SCORE).toFile());
        int yes = score.path("true_token_id").asInt(-1);
        int no = score.path("false_token_id").asInt(-1);
        if (yes < 0 || no < 0) {
            throw new IOException(LOGIT_SCORE + " does not give the answer tokens");
        }
        if (config.path("use_sliding_window").asBoolean(false) || config.path("attention_bias").asBoolean(false)
                || !"silu".equals(config.path("hidden_act").asString())
                || !config.path("rope_scaling").isNull() && !config.path("rope_scaling").isMissingNode()) {
            throw new IOException("Unsupported config.json of a Qwen3-Reranker checkpoint");
        }
        var hyper = new Qwen3Encoder.Config(config.path("vocab_size").asInt(), config.path("hidden_size").asInt(),
                config.path("num_attention_heads").asInt(), config.path("num_key_value_heads").asInt(),
                config.path("head_dim").asInt(), config.path("intermediate_size").asInt(),
                config.path("num_hidden_layers").asInt(), config.path("rms_norm_eps").asDouble(),
                config.path("rope_theta").asDouble(), config.path("max_position_embeddings").asInt());
        RerankPrompt prompt = RerankPrompt.load(directory);
        return new Qwen3Reranker(name(directory), prompt,
                Qwen3Encoder.load(directory, hyper, device, yes, no), hyper.positions());
    }

    /** Loads the tokenizer without the weights: the model can make reads but not run them. */
    static Qwen3Reranker tokenizerOnly(Path directory) throws IOException {
        return new Qwen3Reranker(name(directory), RerankPrompt.load(directory), null, 40960);
    }

    private static String name(Path directory) {
        return directory.toAbsolutePath().normalize().getFileName().toString();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int maxInputTokens() {
        return maxInputTokens;
    }

    /**
     * Sets the token limit of a read.
     *
     * @param tokens the limit, at most the positions of the model.
     */
    public void setMaxInputTokens(int tokens) {
        if (tokens <= 0 || tokens > positions) {
            throw new IllegalArgumentException("The read limit must be 1 to " + positions + ", not " + tokens);
        }
        maxInputTokens = tokens;
    }

    /**
     * Sets the token limit of all reads of one request.
     *
     * @param tokens the limit.
     */
    public void setMaxRequestTokens(long tokens) {
        if (tokens <= 0) {
            throw new IllegalArgumentException("Invalid request token limit " + tokens);
        }
        maxRequestTokens = tokens;
    }

    /**
     * Sets the token budget of a forward pass, padding included. Reads share a
     * pass while they stay within it; one longer read runs alone.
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
    public synchronized Ranking rank(String query, List<String> documents, Options options) {
        List<int[]> reads = reads(query, documents, options);
        long total = reads.stream().mapToLong(r -> r.length).sum();
        if (total > maxRequestTokens) {
            throw new IllegalArgumentException("The request has " + total + " tokens, above the limit of "
                    + maxRequestTokens + "; send fewer or shorter documents");
        }
        float[] margins = margins(reads);
        double[] scores = new double[margins.length];
        for (int i = 0; i < scores.length; i++) {
            scores[i] = 1 / (1 + Math.exp(-margins[i]));
        }
        return new Ranking(scores, total);
    }

    /** Returns the tokens of one read for each document. */
    List<int[]> reads(String query, List<String> documents, Options options) {
        return prompt.reads(options.instruction(), query, documents, options.maxDocumentTokens(), maxInputTokens);
    }

    /** Returns the logit margin of each read, running reads of similar length together. */
    float[] margins(List<int[]> reads) {
        int[] order = IntStream.range(0, reads.size()).boxed()
                .sorted(Comparator.comparingInt((Integer i) -> reads.get(i).length).reversed())
                .mapToInt(Integer::intValue).toArray();
        float[] margins = new float[reads.size()];
        for (int start = 0; start < order.length;) {
            // The longest read of a pass is its first, so it sets the padded length.
            long longest = reads.get(order[start]).length;
            int end = (int) Math.min(order.length, start + Math.max(1, maxBatchTokens / longest));
            List<int[]> batch = new ArrayList<>(end - start);
            for (int i = start; i < end; i++) {
                batch.add(reads.get(order[i]));
            }
            float[] values = encoder.margins(batch);
            for (int i = start; i < end; i++) {
                margins[order[i]] = values[i - start];
            }
            start = end;
        }
        return margins;
    }

    @Override
    public void close() {
        if (encoder != null) {
            encoder.close();
        }
    }
}
