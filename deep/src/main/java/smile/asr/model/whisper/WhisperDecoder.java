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
package smile.asr.model.whisper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.activation.GELU;
import smile.deep.layer.EmbeddingLayer;
import smile.deep.layer.LayerBlock;
import smile.deep.layer.LayerNormLayer;
import smile.deep.layer.LinearLayer;
import smile.deep.layer.ModuleListLayer;
import smile.deep.tensor.Device;
import smile.deep.tensor.Index;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * The text decoder of Whisper: pre-norm transformer layers with causal
 * self-attention over the tokens and cross-attention to the encoded audio. The
 * output head is the token embedding.
 *
 * <p>A decode keeps a {@link Cache}: the self-attention keys and values of the
 * tokens so far, and the cross-attention keys and values of the audio, which are
 * computed once.
 *
 * @author Haifeng Li
 */
public class WhisperDecoder extends LayerBlock {
    /**
     * The hyperparameters.
     *
     * @param vocabSize the number of tokens.
     * @param positions the largest number of tokens of a decode.
     * @param width the model dimension.
     * @param heads the number of attention heads.
     * @param ffn the hidden dimension of the feed-forward network.
     * @param layers the number of transformer layers.
     */
    public record Config(int vocabSize, int positions, int width, int heads, int ffn, int layers) {
        /** Validates the dimensions. */
        public Config {
            if (vocabSize <= 0 || positions <= 0 || width <= 0 || heads <= 0 || ffn <= 0 || layers <= 0
                    || width % heads != 0) {
                throw new IllegalArgumentException("Invalid decoder dimensions");
            }
        }

        /**
         * The decoder of {@code openai/whisper-large-v3}.
         *
         * @return the configuration.
         */
        public static Config largeV3() {
            return new Config(51866, 448, 1280, 20, 5120, 32);
        }
    }

    private static final double EPS = 1e-5;

    private final Config config;
    private final EmbeddingLayer tokens;
    private final EmbeddingLayer positions;
    private final List<Block> blocks = new ArrayList<>();
    private final LayerNormLayer norm;
    /** The token embedding, which is also the output head. */
    private final Tensor embedding;

    /**
     * Constructor of a decoder with random weights.
     *
     * @param config the hyperparameters.
     */
    public WhisperDecoder(Config config) {
        super("WhisperDecoder");
        this.config = config;
        tokens = new EmbeddingLayer(config.vocabSize(), config.width());
        positions = new EmbeddingLayer(config.positions(), config.width());
        ModuleListLayer layers = new ModuleListLayer();
        for (int i = 0; i < config.layers(); i++) {
            Block block = new Block(config);
            blocks.add(block);
            layers.append(block);
        }
        norm = new LayerNormLayer(config.width(), EPS);

        add("embed_tokens", tokens);
        add("embed_positions", positions);
        add("layers", layers);
        add("layer_norm", norm);
        embedding = tokens.namedParameters().get("weight");
    }

    /**
     * Loads the decoder of a checkpoint.
     *
     * @param path the safetensors file.
     * @param prefix the prefix of the decoder's tensor names, {@code "model.decoder."} for Whisper.
     * @param config the hyperparameters.
     * @param device the device to compute on.
     * @param dtype the type of the weights and activations.
     * @return the decoder in evaluation mode.
     * @throws IOException if the file cannot be read.
     * @throws IllegalArgumentException if a weight is missing, unexpected or has the wrong shape.
     */
    public static WhisperDecoder load(Path path, String prefix, Config config, Device device,
                                      ScalarType dtype) throws IOException {
        List<String> names = SafeTensors.listTensors(path.toString()).stream()
                .filter(name -> name.startsWith(prefix))
                .toList();
        Map<String, Tensor> tensors = SafeTensors.read(path.toString(), Device.CPU(), names).tensors();
        try {
            Map<String, Tensor> weights = new LinkedHashMap<>();
            tensors.forEach((name, tensor) -> weights.put(name.substring(prefix.length()), tensor));
            WhisperDecoder decoder = new WhisperDecoder(config);
            decoder.to(device, dtype);
            decoder.loadWeights(weights);
            decoder.eval();
            return decoder;
        } finally {
            tensors.values().forEach(Tensor::close);
        }
    }

    /**
     * Sets all weights. Names are relative to the decoder.
     *
     * @param weights the tensors by name.
     * @throws IllegalArgumentException if a weight is missing, unexpected or has the wrong shape.
     */
    void loadWeights(Map<String, Tensor> weights) {
        // loadStateDict copies with broadcasting, so a wrong shape would go unnoticed.
        namedParameters().forEach((name, parameter) -> {
            Tensor weight = weights.get(name);
            if (weight != null && !Arrays.equals(weight.shape(), parameter.shape())) {
                throw new IllegalArgumentException("Wrong shape of " + name + ": "
                        + Arrays.toString(weight.shape()) + " instead of " + Arrays.toString(parameter.shape()));
            }
        });
        try {
            loadStateDict(weights, true);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Cannot load the decoder: " + e.getMessage(), e);
        }
    }

    /**
     * Returns the hyperparameters.
     *
     * @return the hyperparameters.
     */
    public Config config() {
        return config;
    }

    /**
     * Creates the cache of a decode.
     *
     * @param audio the encoder output of shape {@code [batch, frames, width]}.
     * @return the cache with no tokens. The caller closes it.
     */
    public Cache newCache(Tensor audio) {
        long[] shape = audio.shape();
        if (shape.length != 3 || shape[2] != config.width()) {
            throw new IllegalArgumentException("Audio must be [batch, frames, " + config.width() + "], not "
                    + Arrays.toString(shape));
        }

        Cache cache = new Cache((int) shape[0], config.layers());
        long headDim = config.width() / config.heads();
        try (var guard = Tensor.noGradGuard()) {
            for (int i = 0; i < config.layers(); i++) {
                AutoScope scope = new AutoScope();
                Tensor.push(scope);
                try {
                    Attention cross = blocks.get(i).cross;
                    Tensor input = audio.to(embedding.dtype());
                    cache.audioKeys[i] = keep(cross.split(cross.k.forward(input)).contiguous());
                    cache.audioValues[i] = keep(cross.split(cross.v.forward(input)).contiguous());
                    var options = new Tensor.Options().device(embedding.device()).dtype(embedding.dtype());
                    cache.keys[i] = keep(Tensor.zeros(options, shape[0], config.heads(), config.positions(), headDim));
                    cache.values[i] = keep(Tensor.zeros(options, shape[0], config.heads(), config.positions(), headDim));
                } finally {
                    Tensor.pop();
                }
            }
        }
        return cache;
    }

    /** Takes a tensor out of every scope, as the cache outlives them. */
    private static Tensor keep(Tensor tensor) {
        tensor.detachFromScopes();
        return tensor;
    }

    /**
     * Appends tokens to a decode and returns the scores of the token after them.
     * The first call of a cache may append any number of tokens, later calls one.
     *
     * @param ids the token ids, one row of equal length for each window of the batch.
     * @param cache the cache of the decode.
     * @return {@code [batch, vocabSize]} logits. The caller owns it.
     */
    public Tensor forward(int[][] ids, Cache cache) {
        if (ids.length != cache.batch) {
            throw new IllegalArgumentException("Expected " + cache.batch + " rows of tokens, not " + ids.length);
        }
        int length = ids[0].length;
        if (length == 0 || (cache.length > 0 && length != 1)) {
            throw new IllegalArgumentException("Cannot append " + length + " tokens after " + cache.length);
        }
        if (cache.length + length > config.positions()) {
            throw new IllegalArgumentException("More than " + config.positions() + " tokens");
        }
        int[] flat = new int[cache.batch * length];
        for (int i = 0; i < cache.batch; i++) {
            if (ids[i].length != length) {
                throw new IllegalArgumentException("Rows of tokens differ in length");
            }
            System.arraycopy(ids[i], 0, flat, i * length, length);
        }

        try (var guard = Tensor.noGradGuard()) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Device device = embedding.device();
                Tensor input = Tensor.of(flat, cache.batch, length).to(device);
                Tensor index = Tensor.arange(cache.length, cache.length + length, 1).to(device);
                Tensor x = tokens.forward(input).add(positions.forward(index));
                for (int i = 0; i < blocks.size(); i++) {
                    x = blocks.get(i).forward(x, cache, i);
                }
                Tensor last = norm.forward(x.narrow(1, length - 1, 1));
                Tensor logits = last.matmul(embedding.transpose(0, 1)).reshape(cache.batch, config.vocabSize());
                logits.promoteToParent();
                cache.length += length;
                return logits;
            } finally {
                Tensor.pop();
            }
        }
    }

    /**
     * Not supported, as the decoder needs the audio.
     *
     * @param input ignored.
     * @return never.
     */
    @Override
    public Tensor forward(Tensor input) {
        throw new UnsupportedOperationException("Use forward(int[][], Cache)");
    }

    /** The state of a decode of a batch of windows. */
    public static final class Cache implements AutoCloseable {
        private final int batch;
        private final Tensor[] keys;
        private final Tensor[] values;
        private final Tensor[] audioKeys;
        private final Tensor[] audioValues;
        private int length;

        private Cache(int batch, int layers) {
            this.batch = batch;
            keys = new Tensor[layers];
            values = new Tensor[layers];
            audioKeys = new Tensor[layers];
            audioValues = new Tensor[layers];
        }

        /**
         * Returns the number of tokens in the cache.
         *
         * @return the number of tokens.
         */
        public int length() {
            return length;
        }

        @Override
        public void close() {
            for (Tensor[] tensors : new Tensor[][] {keys, values, audioKeys, audioValues}) {
                for (Tensor tensor : tensors) {
                    if (tensor != null) tensor.close();
                }
            }
        }
    }

    /** A pre-norm transformer layer. */
    private static final class Block extends LayerBlock {
        private final Attention self;
        private final LayerNormLayer selfNorm;
        private final Attention cross;
        private final LayerNormLayer crossNorm;
        private final LinearLayer fc1;
        private final LinearLayer fc2;
        private final LayerNormLayer finalNorm;
        private final GELU gelu = new GELU(false);

        Block(Config config) {
            super("WhisperDecoderLayer");
            self = new Attention(config);
            selfNorm = new LayerNormLayer(config.width(), EPS);
            cross = new Attention(config);
            crossNorm = new LayerNormLayer(config.width(), EPS);
            fc1 = new LinearLayer(config.width(), config.ffn());
            fc2 = new LinearLayer(config.ffn(), config.width());
            finalNorm = new LayerNormLayer(config.width(), EPS);
            add("self_attn", self);
            add("self_attn_layer_norm", selfNorm);
            add("encoder_attn", cross);
            add("encoder_attn_layer_norm", crossNorm);
            add("fc1", fc1);
            add("fc2", fc2);
            add("final_layer_norm", finalNorm);
        }

        /** Runs the layer on the new tokens. The tensors belong to the caller's scope. */
        Tensor forward(Tensor x, Cache cache, int layer) {
            long position = cache.length;
            long length = x.size(1);

            Tensor h = selfNorm.forward(x);
            Tensor query = self.split(self.q.forward(h));
            cache.keys[layer].narrow(2, position, length).put_(self.split(self.k.forward(h)), Index.Ellipsis);
            cache.values[layer].narrow(2, position, length).put_(self.split(self.v.forward(h)), Index.Ellipsis);
            Tensor keys = cache.keys[layer].narrow(2, 0, position + length);
            Tensor values = cache.values[layer].narrow(2, 0, position + length);
            // One token after the cache sees all of it; the first tokens must not see later ones.
            x = x.add(self.merge(query, keys, values, length > 1));

            query = cross.split(cross.q.forward(crossNorm.forward(x)));
            x = x.add(cross.merge(query, cache.audioKeys[layer], cache.audioValues[layer], false));
            return x.add(fc2.forward(gelu.forward(fc1.forward(finalNorm.forward(x)))));
        }

        @Override
        public Tensor forward(Tensor x) {
            throw new UnsupportedOperationException("Use forward(Tensor, Cache, int)");
        }
    }

    /** The projections of multi-head attention. */
    private static final class Attention extends LayerBlock {
        private final LinearLayer q;
        private final LinearLayer k;
        private final LinearLayer v;
        private final LinearLayer out;
        private final int heads;

        Attention(Config config) {
            super("WhisperAttention");
            heads = config.heads();
            q = new LinearLayer(config.width(), config.width());
            k = new LinearLayer(config.width(), config.width(), false);
            v = new LinearLayer(config.width(), config.width());
            out = new LinearLayer(config.width(), config.width());
            add("q_proj", q);
            add("k_proj", k);
            add("v_proj", v);
            add("out_proj", out);
        }

        /** {@code [batch, length, width]} to {@code [batch, heads, length, headDim]}. */
        Tensor split(Tensor x) {
            return x.reshape(x.size(0), x.size(1), heads, x.size(2) / heads).transpose(1, 2);
        }

        /** Attends and projects back to {@code [batch, length, width]}. */
        Tensor merge(Tensor query, Tensor key, Tensor value, boolean causal) {
            Tensor attended = Tensor.scaledDotProductAttention(query, key, value, null, 0.0, causal, null, false);
            long batch = query.size(0);
            long length = query.size(2);
            return out.forward(attended.transpose(1, 2).reshape(batch, length, heads * query.size(3)));
        }

        @Override
        public Tensor forward(Tensor x) {
            throw new UnsupportedOperationException("Use split and merge");
        }
    }
}
