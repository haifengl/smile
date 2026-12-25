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
package smile.embedding.model.gemma;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;
import smile.deep.tensor.Device;
import smile.deep.tensor.Index;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.embedding.EmbeddingModel;
import smile.llm.tokenizer.GemmaTokenizer;
import smile.util.AutoScope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The text path of EmbeddingGemma 2: a transformer encoder whose layers attend
 * in both directions, most of them within a window, and add a projection of the
 * input embedding (per-layer embeddings) after the feed-forward network. The
 * vector of a text is the mean of its projected token states, scaled to length
 * 1. The image and audio towers of the checkpoint are not used.
 * <p>
 * The layers run in bfloat16 or float32; float16 overflows. A model is safe for
 * use by one thread at a time.
 *
 * @author Haifeng Li
 */
public class EmbeddingGemma2 implements EmbeddingModel {
    /**
     * The hyperparameters.
     *
     * @param vocabSize the number of tokens.
     * @param width the model dimension.
     * @param heads the number of query heads.
     * @param ffn the hidden dimension of the feed-forward network.
     * @param perLayerWidth the dimension of a per-layer embedding.
     * @param dimensions the length of a vector.
     * @param window the positions that a windowed layer sees on each side.
     * @param layers the layers.
     * @param eps the term added by the normalizations.
     */
    public record Config(int vocabSize, int width, int heads, int ffn, int perLayerWidth, int dimensions,
                         int window, List<LayerConfig> layers, double eps) {
        /**
         * Reads the {@code text_config} of a {@code config.json}.
         *
         * @param root the content of the file.
         * @return the configuration.
         * @throws IOException if the file describes another model.
         */
        public static Config of(JsonNode root) throws IOException {
            if (!"embedding_gemma2".equals(root.path("model_type").asString(""))) {
                throw new IOException("Not an EmbeddingGemma 2 checkpoint");
            }
            JsonNode text = root.path("text_config");
            List<LayerConfig> layers = new ArrayList<>();
            JsonNode types = text.path("layer_types");
            for (int i = 0; i < types.size(); i++) {
                String type = types.get(i).asString();
                boolean full = type.equals("full_attention");
                JsonNode own = text.path("per_layer_config").path(String.format("%02d", i));
                layers.add(new LayerConfig(full,
                        own.path("head_dim").asInt(text.path("head_dim").asInt()),
                        own.path("num_key_value_heads").asInt(text.path("num_key_value_heads").asInt()),
                        text.path("rope_parameters").path(type).path("rope_theta").asDouble()));
            }
            return new Config(text.path("vocab_size").asInt(), text.path("hidden_size").asInt(),
                    text.path("num_attention_heads").asInt(), text.path("intermediate_size").asInt(),
                    text.path("hidden_size_per_layer_input").asInt(), text.path("embedding_dim").asInt(),
                    text.path("sliding_window").asInt(), List.copyOf(layers), text.path("rms_norm_eps").asDouble());
        }
    }

    /**
     * The hyperparameters of a layer.
     *
     * @param full whether the layer sees the whole input, not a window.
     * @param headDim the dimension of a head.
     * @param keyValueHeads the number of key and value heads.
     * @param theta the base of the rotary position embedding.
     */
    public record LayerConfig(boolean full, int headDim, int keyValueHeads, double theta) {
    }

    /** The token limit of an input, from the model card. */
    public static final int MAX_INPUT_TOKENS = 8192;
    /** Weights of the image and audio towers, which text does not need. */
    private static final List<String> UNUSED = List.of("vision_tower.", "audio_tower.", "embed_vision.", "embed_audio.");

    private final String name;
    private final Config config;
    private final GemmaTokenizer tokenizer;
    private final Map<String, String> prompts;
    private final Device device;
    private final ScalarType dtype;
    private final Tensor embedding;
    private final Tensor embeddingScale;
    private final Tensor perLayerProjection;
    private final Tensor perLayerNorm;
    private final Tensor norm;
    private final Tensor projection;
    private final List<Layer> layers = new ArrayList<>();
    /** Every weight tensor, to close. */
    private final List<Tensor> weights = new ArrayList<>();
    /** The token budget of a forward pass: inputs times the longest of them. */
    private int maxBatchTokens = 16384;

    /** The weights of a layer. Linear weights are stored as {@code [in, out]}. */
    private record Layer(LayerConfig config, Tensor inputNorm, Tensor q, Tensor k, Tensor v, Tensor o,
                         Tensor qNorm, Tensor kNorm, Tensor postAttentionNorm, Tensor preFeedForwardNorm,
                         Tensor gate, Tensor up, Tensor down, Tensor postFeedForwardNorm,
                         Tensor perLayerGate, Tensor perLayerOut, Tensor perLayerNorm, Tensor scalar) {
    }

    /**
     * Loads a checkpoint.
     *
     * @param directory the directory with {@code config.json}, {@code tokenizer.json} and
     *                  {@code model.safetensors}.
     * @param device the device to compute on.
     * @param dtype bfloat16 or float32.
     * @return the model.
     * @throws IOException if a file cannot be read.
     * @throws IllegalArgumentException if a weight is missing, unexpected or has the wrong shape.
     */
    public static EmbeddingGemma2 load(Path directory, Device device, ScalarType dtype) throws IOException {
        if (dtype != ScalarType.BFloat16 && dtype != ScalarType.Float) {
            throw new IllegalArgumentException("EmbeddingGemma 2 needs bfloat16 or float32, not " + dtype);
        }
        var mapper = new ObjectMapper();
        Config config = Config.of(mapper.readTree(directory.resolve("config.json").toFile()));
        var tokenizer = GemmaTokenizer.load(directory.resolve("tokenizer.json"));

        Map<String, String> prompts = new LinkedHashMap<>();
        Path sentence = directory.resolve("config_sentence_transformers.json");
        if (Files.isRegularFile(sentence)) {
            for (var entry : mapper.readTree(sentence.toFile()).path("prompts").properties()) {
                prompts.put(entry.getKey(), entry.getValue().asString());
            }
        }

        String file = directory.resolve("model.safetensors").toString();
        List<String> names = SafeTensors.listTensors(file).stream()
                .filter(name -> UNUSED.stream().noneMatch(name::startsWith))
                .toList();
        Map<String, Tensor> tensors = SafeTensors.read(file, Device.CPU(), names).tensors();
        try {
            return new EmbeddingGemma2(directory.toAbsolutePath().normalize().getFileName().toString(),
                    config, tokenizer, Map.copyOf(prompts), new HashMap<>(tensors), device, dtype);
        } finally {
            tensors.values().forEach(Tensor::close);
        }
    }

    EmbeddingGemma2(String name, Config config, GemmaTokenizer tokenizer, Map<String, String> prompts,
                    Map<String, Tensor> tensors, Device device, ScalarType dtype) {
        this.name = name;
        this.config = config;
        this.tokenizer = tokenizer;
        this.prompts = prompts;
        this.device = device;
        this.dtype = dtype;

        long width = config.width();
        long perLayer = config.perLayerWidth();
        try (var guard = Tensor.noGradGuard()) {
            var take = new Loader(tensors);
            embedding = take.weight("language_model.embed_tokens.weight", config.vocabSize(), width);
            perLayerProjection = take.linear("language_model.ple.per_layer_model_projection",
                    config.layers().size() * perLayer, width);
            perLayerNorm = take.weight("language_model.ple.per_layer_projection_norm.weight", perLayer);
            norm = take.weight("language_model.norm.weight", width);
            projection = take.linear("language_model.embedding_projection", config.dimensions(), width);
            for (int i = 0; i < config.layers().size(); i++) {
                LayerConfig layer = config.layers().get(i);
                String p = "language_model.layers." + i + ".";
                long head = layer.headDim();
                long q = config.heads() * head;
                long kv = layer.keyValueHeads() * head;
                layers.add(new Layer(layer,
                        take.weight(p + "input_layernorm.weight", width),
                        take.linear(p + "self_attn.q_proj", q, width),
                        take.linear(p + "self_attn.k_proj", kv, width),
                        take.linear(p + "self_attn.v_proj", kv, width),
                        take.linear(p + "self_attn.o_proj", width, q),
                        take.weight(p + "self_attn.q_norm.weight", head),
                        take.weight(p + "self_attn.k_norm.weight", head),
                        take.weight(p + "post_attention_layernorm.weight", width),
                        take.weight(p + "pre_feedforward_layernorm.weight", width),
                        take.linear(p + "mlp.gate_proj", config.ffn(), width),
                        take.linear(p + "mlp.up_proj", config.ffn(), width),
                        take.linear(p + "mlp.down_proj", width, config.ffn()),
                        take.weight(p + "post_feedforward_layernorm.weight", width),
                        take.linear(p + "ple_block.per_layer_input_gate", perLayer, width),
                        take.linear(p + "ple_block.per_layer_projection", width, perLayer),
                        take.weight(p + "ple_block.post_per_layer_input_norm.weight", width),
                        take.weight(p + "layer_scalar", 1)));
            }
            if (!tensors.isEmpty()) {
                close();
                throw new IllegalArgumentException("Unexpected weights: " + tensors.keySet().stream().sorted().toList());
            }
            // transformers rounds the scale to the weight type, which matters in bfloat16.
            embeddingScale = take.keep(Tensor.of(new float[] {(float) Math.sqrt(width)}, 1).to(device, dtype));
        }
    }

    /** Moves weights to the device, and checks that each one is there with its shape. */
    private class Loader {
        private final Map<String, Tensor> tensors;

        Loader(Map<String, Tensor> tensors) {
            this.tensors = tensors;
        }

        Tensor weight(String name, long... shape) {
            Tensor tensor = tensors.remove(name);
            if (tensor == null || !Arrays.equals(tensor.shape(), shape)) {
                close();
                throw new IllegalArgumentException(tensor == null ? "Missing weight " + name
                        : "Wrong shape of " + name + ": " + Arrays.toString(tensor.shape())
                                + " instead of " + Arrays.toString(shape));
            }
            return keep(tensor.to(device, dtype));
        }

        /** The weight of a linear layer, stored as {@code [out, in]}, turned around for a matmul. */
        Tensor linear(String name, long out, long in) {
            try (AutoScope scope = new AutoScope()) {
                Tensor.push(scope);
                try {
                    Tensor turned = weight(name + ".weight", out, in).transpose(0, 1).contiguous();
                    return keep(turned);
                } finally {
                    Tensor.pop();
                }
            }
        }

        Tensor keep(Tensor tensor) {
            tensor.detachFromScopes();
            weights.add(tensor);
            return tensor;
        }
    }

    /**
     * Sets the token budget of a forward pass. {@link #embed} puts inputs of
     * similar length together while the number of inputs times the longest
     * stays within it; one longer input runs alone.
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
    public String name() {
        return name;
    }

    @Override
    public int dimensions() {
        return config.dimensions();
    }

    @Override
    public int[] supportedDimensions() {
        return IntStream.of(128, 256, 512, config.dimensions()).filter(d -> d <= config.dimensions())
                .distinct().toArray();
    }

    @Override
    public int maxInputTokens() {
        return MAX_INPUT_TOKENS;
    }

    @Override
    public int maxInputCharacters() {
        return MAX_INPUT_TOKENS * tokenizer.maxTokenLength();
    }

    @Override
    public int vocabularySize() {
        return config.vocabSize();
    }

    @Override
    public Map<String, String> prompts() {
        return prompts;
    }

    @Override
    public int[] tokenize(String text) {
        return tokenizer.encode(text, true, true);
    }

    @Override
    public float[][] embed(int[][] tokens) {
        for (int[] input : tokens) {
            if (input.length == 0 || input.length > MAX_INPUT_TOKENS) {
                throw new IllegalArgumentException("An input must have 1 to " + MAX_INPUT_TOKENS
                        + " tokens, not " + input.length);
            }
            for (int id : input) {
                if (id < 0 || id >= config.vocabSize()) {
                    throw new IllegalArgumentException("Unknown token id " + id);
                }
            }
        }

        float[][] vectors = new float[tokens.length][];
        Integer[] order = IntStream.range(0, tokens.length).boxed().toArray(Integer[]::new);
        Arrays.sort(order, Comparator.comparingInt(i -> tokens[i].length));
        for (int start = 0; start < order.length;) {
            int end = start + 1;
            // Sorted by length, so the last input of a group is its longest.
            while (end < order.length && (long) (end - start + 1) * tokens[order[end]].length <= maxBatchTokens) {
                end++;
            }
            int[][] group = new int[end - start][];
            for (int i = start; i < end; i++) {
                group[i - start] = tokens[order[i]];
            }
            float[][] result = forward(group, null);
            for (int i = start; i < end; i++) {
                vectors[order[i]] = result[i - start];
            }
            start = end;
        }
        return vectors;
    }

    /**
     * Runs one batch, padded on the right to its longest input.
     *
     * @param observer called with the states after each layer, or null.
     */
    float[][] forward(int[][] tokens, BiConsumer<Integer, Tensor> observer) {
        int batch = tokens.length;
        int length = Arrays.stream(tokens).mapToInt(t -> t.length).max().orElseThrow();
        int[] ids = new int[batch * length];
        float[] valid = new float[batch * length];
        boolean padded = false;
        for (int i = 0; i < batch; i++) {
            System.arraycopy(tokens[i], 0, ids, i * length, tokens[i].length);
            Arrays.fill(valid, i * length, i * length + tokens[i].length, 1);
            padded |= tokens[i].length < length;
        }

        try (var guard = Tensor.noGradGuard()) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor index = Tensor.of(ids, batch * length).to(device, ScalarType.Int64);
                Tensor x = embedding.get(Index.of(index)).reshape(batch, length, config.width()).mul(embeddingScale);
                Tensor perLayer = x.matmul(perLayerProjection).mul(Math.pow(config.width(), -0.5))
                        .reshape(batch, length, config.layers().size(), config.perLayerWidth());
                perLayer = rmsNorm(perLayer, perLayerNorm);

                Tensor mask = Tensor.of(valid, batch, length).to(device);
                Tensor positions = Tensor.arange(0, length, 1).to(device);
                Tensor fullMask = null;
                Tensor windowMask = null;
                Tensor keys = padded ? mask.gt(0.5).reshape(batch, 1, 1, length) : null;
                if (padded) {
                    fullMask = keys;
                }
                if (length > config.window() + 1) {
                    Tensor band = positions.unsqueeze(1).sub(positions.unsqueeze(0)).abs().le(config.window());
                    windowMask = band.reshape(1, 1, length, length);
                }
                if (padded) {
                    Tensor band = windowMask != null ? windowMask
                            : Tensor.of(new boolean[] {true}, 1, 1, 1, 1).to(device);
                    // A padding position also sees itself: a position that sees nothing gives NaN,
                    // which the next layer would spread to the whole input.
                    Tensor self = positions.unsqueeze(1).eq(positions.unsqueeze(0)).reshape(1, 1, length, length);
                    windowMask = band.and(keys).or(self);
                }

                Map<Double, Tensor[]> rotations = new HashMap<>();
                for (int i = 0; i < layers.size(); i++) {
                    Layer layer = layers.get(i);
                    Tensor[] rotation = rotations.computeIfAbsent(layer.config().theta(),
                            theta -> rotation(positions, layer.config()));
                    Tensor own = perLayer.narrow(2, i, 1).reshape(batch, length, config.perLayerWidth());
                    x = encode(layer, x, own, rotation, layer.config().full() ? fullMask : windowMask);
                    if (observer != null) {
                        observer.accept(i, x);
                    }
                }

                // Pool and normalize in float32.
                Tensor states = rmsNorm(x, norm).matmul(projection).to(ScalarType.Float);
                Tensor weight = mask.reshape(batch, length, 1);
                Tensor mean = states.mul(weight).sum(1, false).div(weight.sum(1, false));
                Tensor scale = mean.pow(2).sum(1, true).pow(0.5);
                float[] flat = mean.div(scale).to(Device.CPU()).floatArray();

                int dimensions = config.dimensions();
                float[][] vectors = new float[batch][];
                for (int i = 0; i < batch; i++) {
                    vectors[i] = Arrays.copyOfRange(flat, i * dimensions, (i + 1) * dimensions);
                }
                return vectors;
            } finally {
                Tensor.pop();
            }
        }
    }

    /** Runs one layer. Its intermediate tensors are freed on return. */
    private Tensor encode(Layer layer, Tensor x, Tensor perLayer, Tensor[] rotation, Tensor mask) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            x = x.add(rmsNorm(attention(layer, rmsNorm(x, layer.inputNorm()), rotation, mask),
                    layer.postAttentionNorm()));
            Tensor h = rmsNorm(x, layer.preFeedForwardNorm());
            h = gelu(h.matmul(layer.gate())).mul(h.matmul(layer.up())).matmul(layer.down());
            x = x.add(rmsNorm(h, layer.postFeedForwardNorm()));
            h = gelu(x.matmul(layer.perLayerGate())).mul(perLayer).matmul(layer.perLayerOut());
            x = x.add(rmsNorm(h, layer.perLayerNorm())).mul(layer.scalar());
            x.promoteToParent();
            return x;
        } finally {
            Tensor.pop();
        }
    }

    /** The cosines and sines of the rotary position embedding, {@code [1, 1, length, headDim]}. */
    private Tensor[] rotation(Tensor positions, LayerConfig layer) {
        int half = layer.headDim() / 2;
        float[] frequencies = new float[half];
        for (int i = 0; i < half; i++) {
            frequencies[i] = (float) (1 / Math.pow(layer.theta(), 2.0 * i / layer.headDim()));
        }
        long length = positions.size(0);
        Tensor angles = positions.to(ScalarType.Float).reshape(length, 1)
                .mul(Tensor.of(frequencies, 1, half).to(device));
        angles = Tensor.cat(1, angles, angles).reshape(1, 1, length, layer.headDim());
        return new Tensor[] {angles.cos().to(dtype), angles.sin().to(dtype)};
    }

    private static Tensor rotate(Tensor x, Tensor[] rotation) {
        long half = x.size(3) / 2;
        Tensor turned = Tensor.cat(3, x.narrow(3, half, half).neg(), x.narrow(3, 0, half));
        return x.mul(rotation[0]).add(turned.mul(rotation[1]));
    }

    private Tensor attention(Layer layer, Tensor x, Tensor[] rotation, Tensor mask) {
        long batch = x.size(0);
        long length = x.size(1);
        int head = layer.config().headDim();
        int heads = config.heads();
        int keyValueHeads = layer.config().keyValueHeads();
        Tensor q = x.matmul(layer.q()).reshape(batch, length, heads, head).transpose(1, 2);
        Tensor k = x.matmul(layer.k()).reshape(batch, length, keyValueHeads, head).transpose(1, 2);
        Tensor v = x.matmul(layer.v()).reshape(batch, length, keyValueHeads, head).transpose(1, 2);
        q = rotate(rmsNorm(q, layer.qNorm()), rotation);
        k = rotate(rmsNorm(k, layer.kNorm()), rotation);
        v = rmsNorm(v, null);
        // The scale is 1, not 1/sqrt(headDim): q and k are normalized.
        Tensor attended = Tensor.scaledDotProductAttention(q, k, v, mask, 0.0, false, 1.0, true);
        return attended.transpose(1, 2).reshape(batch, length, (long) heads * head).matmul(layer.o());
    }

    /** RMS normalization in float32, times {@code weight} if there is one. */
    private Tensor rmsNorm(Tensor x, Tensor weight) {
        Tensor values = x.to(ScalarType.Float);
        Tensor result = values.mul(values.pow(2).mean(-1, true).add(config.eps()).pow(-0.5));
        if (weight != null) {
            result = result.mul(weight.to(ScalarType.Float));
        }
        return result.to(dtype);
    }

    /** GELU with the tanh approximation, computed in float32. */
    private Tensor gelu(Tensor x) {
        Tensor values = x.to(ScalarType.Float);
        Tensor inner = values.add(values.pow(3).mul(0.044715)).mul(Math.sqrt(2 / Math.PI));
        return values.mul(inner.tanh().add(1.0)).mul(0.5).to(dtype);
    }

    @Override
    public void close() {
        weights.forEach(Tensor::close);
        weights.clear();
    }
}
