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
package smile.llm.audio;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.activation.GELU;
import smile.deep.layer.Conv1dLayer;
import smile.deep.layer.EmbeddingLayer;
import smile.deep.layer.LayerBlock;
import smile.deep.layer.LayerNormLayer;
import smile.deep.layer.LinearLayer;
import smile.deep.layer.ModuleListLayer;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * The audio encoder of Whisper: two convolutions that halve the frame rate, a
 * learned position embedding and pre-norm transformer layers with full
 * (unmasked) self-attention. It turns the log-mel features of 30 second windows
 * into one vector per 20 ms.
 *
 * @author Haifeng Li
 */
public class WhisperEncoder extends LayerBlock {
    /**
     * The hyperparameters.
     *
     * @param melBins the number of mel bins of the input.
     * @param positions the number of output frames of a window.
     * @param width the model dimension.
     * @param heads the number of attention heads.
     * @param ffn the hidden dimension of the feed-forward network.
     * @param layers the number of transformer layers.
     */
    public record Config(int melBins, int positions, int width, int heads, int ffn, int layers) {
        /** Validates the dimensions. */
        public Config {
            if (melBins <= 0 || positions <= 0 || width <= 0 || heads <= 0 || ffn <= 0 || layers <= 0
                    || width % heads != 0) {
                throw new IllegalArgumentException("Invalid encoder dimensions");
            }
        }

        /**
         * The encoder of {@code openai/whisper-large-v3}.
         *
         * @return the configuration.
         */
        public static Config largeV3() {
            return new Config(128, 1500, 1280, 20, 5120, 32);
        }
    }

    private static final double EPS = 1e-5;

    private final Config config;
    private final Conv1dLayer conv1;
    private final Conv1dLayer conv2;
    private final EmbeddingLayer positions;
    private final List<Block> blocks = new ArrayList<>();
    private final LayerNormLayer norm;
    private final GELU gelu = new GELU(false);

    /**
     * Constructor of an encoder with uninitialized weights.
     *
     * @param config the hyperparameters.
     */
    public WhisperEncoder(Config config) {
        super("WhisperEncoder");
        this.config = config;
        conv1 = new Conv1dLayer(config.melBins(), config.width(), 3, 1, 1, 1, 1, true, "zeros");
        conv2 = new Conv1dLayer(config.width(), config.width(), 3, 2, 1, 1, 1, true, "zeros");
        positions = new EmbeddingLayer(config.positions(), config.width());
        ModuleListLayer layers = new ModuleListLayer();
        for (int i = 0; i < config.layers(); i++) {
            Block block = new Block(config);
            blocks.add(block);
            layers.append(block);
        }
        norm = new LayerNormLayer(config.width(), EPS);

        add("conv1", conv1);
        add("conv2", conv2);
        add("embed_positions", positions);
        add("layers", layers);
        add("layer_norm", norm);
    }

    /**
     * Loads the encoder of a checkpoint.
     *
     * @param path the safetensors file.
     * @param prefix the prefix of the encoder's tensor names, {@code "model.encoder."} for Whisper.
     * @param config the hyperparameters.
     * @param device the device to compute on.
     * @param dtype the type of the weights and activations.
     * @return the encoder in evaluation mode.
     * @throws IOException if the file cannot be read.
     * @throws IllegalArgumentException if a weight is missing, unexpected or has the wrong shape.
     */
    public static WhisperEncoder load(Path path, String prefix, Config config, Device device,
                                      smile.deep.tensor.ScalarType dtype) throws IOException {
        List<String> names = SafeTensors.listTensors(path.toString()).stream()
                .filter(name -> name.startsWith(prefix))
                .toList();
        Map<String, Tensor> tensors = SafeTensors.read(path.toString(), Device.CPU(), names).tensors();
        try {
            Map<String, Tensor> weights = new LinkedHashMap<>();
            tensors.forEach((name, tensor) -> weights.put(name.substring(prefix.length()), tensor));
            WhisperEncoder encoder = new WhisperEncoder(config);
            encoder.to(device, dtype);
            encoder.loadWeights(weights);
            encoder.eval();
            return encoder;
        } finally {
            tensors.values().forEach(Tensor::close);
        }
    }

    /**
     * Sets all weights. Names are relative to the encoder.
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
            throw new IllegalArgumentException("Cannot load the encoder: " + e.getMessage(), e);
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
     * Encodes a batch of windows.
     *
     * @param features log-mel features of shape {@code [batch, melBins, 2 * positions]}.
     * @return {@code [batch, positions, width]}. The caller owns it.
     */
    @Override
    public Tensor forward(Tensor features) {
        long[] shape = features.shape();
        if (shape.length != 3 || shape[1] != config.melBins() || shape[2] != 2L * config.positions()) {
            throw new IllegalArgumentException("Features must be [batch, " + config.melBins() + ", "
                    + 2 * config.positions() + "], not " + Arrays.toString(shape));
        }

        try (var guard = Tensor.noGradGuard()) {
            Tensor x;
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor input = features.to(conv1.weight().dtype());
                Tensor hidden = gelu.forward(conv1.forward(input));
                hidden = gelu.forward(conv2.forward(hidden)).transpose(1, 2);
                Tensor index = Tensor.arange(0, config.positions(), 1).to(hidden.device());
                x = hidden.add(positions.forward(index));
                x.promoteToParent();
            } finally {
                Tensor.pop();
            }

            // A scope per layer, so that activations do not pile up across layers.
            for (Block block : blocks) {
                Tensor next = block.forward(x);
                x.close();
                x = next;
            }
            Tensor output = norm.forward(x);
            x.close();
            return output;
        }
    }

    /** A pre-norm transformer layer. */
    private static final class Block extends LayerBlock {
        private final SelfAttention attention;
        private final LayerNormLayer attentionNorm;
        private final LinearLayer fc1;
        private final LinearLayer fc2;
        private final LayerNormLayer finalNorm;
        private final GELU gelu = new GELU(false);

        Block(Config config) {
            super("WhisperEncoderLayer");
            attention = new SelfAttention(config);
            attentionNorm = new LayerNormLayer(config.width(), EPS);
            fc1 = new LinearLayer(config.width(), config.ffn());
            fc2 = new LinearLayer(config.ffn(), config.width());
            finalNorm = new LayerNormLayer(config.width(), EPS);
            add("self_attn", attention);
            add("self_attn_layer_norm", attentionNorm);
            add("fc1", fc1);
            add("fc2", fc2);
            add("final_layer_norm", finalNorm);
        }

        @Override
        public Tensor forward(Tensor x) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor h = x.add(attention.forward(attentionNorm.forward(x)));
                Tensor out = h.add(fc2.forward(gelu.forward(fc1.forward(finalNorm.forward(h)))));
                out.promoteToParent();
                return out;
            } finally {
                Tensor.pop();
            }
        }
    }

    /** Multi-head attention of every frame to every frame. */
    private static final class SelfAttention extends LayerBlock {
        private final LinearLayer q;
        private final LinearLayer k;
        private final LinearLayer v;
        private final LinearLayer out;
        private final int heads;

        SelfAttention(Config config) {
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

        @Override
        public Tensor forward(Tensor x) {
            long batch = x.size(0);
            long frames = x.size(1);
            long width = x.size(2);
            Tensor query = split(q.forward(x), batch, frames);
            Tensor key = split(k.forward(x), batch, frames);
            Tensor value = split(v.forward(x), batch, frames);
            Tensor attended = Tensor.scaledDotProductAttention(query, key, value, null, 0.0, false, null, false);
            return out.forward(attended.transpose(1, 2).reshape(batch, frames, width));
        }

        /** {@code [batch, frames, width]} to {@code [batch, heads, frames, headDim]}. */
        private Tensor split(Tensor x, long batch, long frames) {
            return x.reshape(batch, frames, heads, x.size(2) / heads).transpose(1, 2);
        }
    }
}
