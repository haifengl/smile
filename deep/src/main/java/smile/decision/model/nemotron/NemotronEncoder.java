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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;
import tools.jackson.databind.ObjectMapper;

/**
 * A dense transformer encoder without a cache: Ministral 3 with attention in
 * both directions, YaRN rotary positions, and a query scale that grows with the
 * position. The rows of all reads of a pass share the norms, projections and
 * feed-forward networks, so reads need no padding.
 *
 * @author Haifeng Li
 */
class NemotronEncoder implements AutoCloseable {
    /** The hyperparameters. */
    record Config(int vocabSize, int width, int heads, int keyValueHeads, int headDim, int ffn, int layers,
                  double eps, double theta, double factor, int originalPositions, double betaFast,
                  double betaSlow, double queryScale) {
    }

    /**
     * The rows that one attention reads: the queries are {@code length} rows from
     * {@code start}, and the keys are those of the key ranges, each a start and a
     * length.
     */
    record Span(int start, int length, int[][] keys) {
    }

    /** The rows of a pass of the feed-forward network, which bounds its memory. */
    private static final int FFN_ROWS = 4096;

    private final Config config;
    private final Device device;
    private final Tensor[][] layers;
    private final Tensor embedding;
    private final Tensor norm;
    private final Tensor head;
    private final List<Tensor> weights = new ArrayList<>();
    private final float[] frequencies;

    private NemotronEncoder(Config config, Device device, Map<String, Tensor> tensors) {
        this.config = config;
        this.device = device;
        long width = config.width();
        long query = (long) config.heads() * config.headDim();
        long keyValue = (long) config.keyValueHeads() * config.headDim();
        this.embedding = take(tensors, "model.embed_tokens.weight", config.vocabSize(), width);
        this.norm = take(tensors, "model.norm.weight", width);
        this.head = take(tensors, "lm_head.weight", config.vocabSize(), width);
        this.layers = new Tensor[config.layers()][];
        for (int i = 0; i < layers.length; i++) {
            String p = "model.layers." + i + ".";
            layers[i] = new Tensor[] {
                    take(tensors, p + "input_layernorm.weight", width),
                    take(tensors, p + "self_attn.q_proj.weight", query, width),
                    take(tensors, p + "self_attn.k_proj.weight", keyValue, width),
                    take(tensors, p + "self_attn.v_proj.weight", keyValue, width),
                    take(tensors, p + "self_attn.o_proj.weight", width, query),
                    take(tensors, p + "post_attention_layernorm.weight", width),
                    take(tensors, p + "mlp.gate_proj.weight", config.ffn(), width),
                    take(tensors, p + "mlp.up_proj.weight", config.ffn(), width),
                    take(tensors, p + "mlp.down_proj.weight", width, config.ffn())
            };
        }
        if (!tensors.isEmpty()) {
            throw new IllegalArgumentException("Unexpected weights: " + new TreeSet<>(tensors.keySet()));
        }
        this.frequencies = frequencies(config);
    }

    private Tensor take(Map<String, Tensor> tensors, String name, long... shape) {
        Tensor tensor = tensors.remove(name);
        if (tensor == null || !java.util.Arrays.equals(tensor.shape(), shape)) {
            throw new IllegalArgumentException(tensor == null ? "Missing weight " + name
                    : "Wrong shape of " + name + ": " + java.util.Arrays.toString(tensor.shape()));
        }
        weights.add(tensor);
        return tensor;
    }

    /** Loads the weights of a checkpoint directory in bfloat16. */
    static NemotronEncoder load(Path directory, Config config, Device device) throws IOException {
        var index = new ObjectMapper().readTree(directory.resolve("model.safetensors.index.json").toFile());
        var shards = new TreeSet<String>();
        index.path("weight_map").properties().forEach(e -> shards.add(e.getValue().asString()));
        Map<String, Tensor> tensors = new HashMap<>();
        try {
            for (String shard : shards) {
                SafeTensors.read(directory.resolve(shard).toString(), device).tensors().forEach((name, tensor) -> {
                    tensor.detachFromScopes();
                    tensors.put(name, tensor);
                });
            }
            return new NemotronEncoder(config, device, new HashMap<>(tensors));
        } catch (IOException | RuntimeException e) {
            tensors.values().forEach(Tensor::close);
            throw e;
        }
    }

    /** The inverse frequencies of YaRN, in the float32 steps of {@code transformers}. */
    static float[] frequencies(Config config) {
        int dim = config.headDim();
        double base = config.theta();
        double low = Math.floor(correction(config.betaFast(), dim, base, config.originalPositions()));
        double high = Math.ceil(correction(config.betaSlow(), dim, base, config.originalPositions()));
        low = Math.max(low, 0);
        high = Math.min(high, dim - 1);
        if (low == high) {
            high += 0.001;
        }
        float[] frequencies = new float[dim / 2];
        for (int i = 0; i < frequencies.length; i++) {
            float power = (float) Math.pow(base, (float) (2 * i) / dim);
            float ramp = Math.clamp((i - (float) low) / (float) (high - low), 0f, 1f);
            float interpolated = 1.0f / ((float) config.factor() * power);
            float extrapolated = 1.0f / power;
            frequencies[i] = interpolated * ramp + extrapolated * (1 - ramp);
        }
        return frequencies;
    }

    private static double correction(double rotations, int dim, double base, int positions) {
        return dim * Math.log(positions / (rotations * 2 * Math.PI)) / (2 * Math.log(base));
    }

    /**
     * Runs the encoder and returns the scores of the label tokens at some rows.
     *
     * @param ids the token of each row.
     * @param positions the position of each row.
     * @param spans the attention blocks, whose queries cover the rows in order.
     * @param marks the rows to read.
     * @param labels the label tokens of each mark.
     * @return the logits of the labels of each mark.
     */
    float[][] forward(int[] ids, int[] positions, List<Span> spans, int[] marks, int[][] labels) {
        int rows = ids.length;
        try (var guard = Tensor.noGradGuard()) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor x = embedding.indexSelect(0, Tensor.of(ids, rows).to(device));
                Tensor[] rotation = rotation(positions);
                for (Tensor[] layer : layers) {
                    Tensor next = encode(layer, x, rotation, spans);
                    // The states of 34 layers of a long read would not fit on the device.
                    x.close();
                    x = next;
                }
                Tensor states = rmsNorm(x.indexSelect(0, Tensor.of(marks, marks.length).to(device)), norm)
                        .to(ScalarType.Float);
                float[][] logits = new float[marks.length][];
                for (int i = 0; i < marks.length; i++) {
                    Tensor codes = Tensor.of(labels[i], labels[i].length).to(device);
                    Tensor weight = head.indexSelect(0, codes).to(ScalarType.Float);
                    logits[i] = weight.matmul(states.narrow(0, i, 1).reshape(config.width(), 1))
                            .to(Device.CPU()).floatArray();
                }
                return logits;
            } finally {
                Tensor.pop();
            }
        }
    }

    /** The cosines and sines of each row, and the scale of its query, {@code [rows, 1, headDim or 1]}. */
    private Tensor[] rotation(int[] positions) {
        int rows = positions.length;
        int half = frequencies.length;
        float[] angles = new float[rows * config.headDim()];
        float[] scale = new float[rows];
        float beta = (float) config.queryScale();
        for (int r = 0; r < rows; r++) {
            for (int i = 0; i < half; i++) {
                float angle = positions[r] * frequencies[i];
                angles[r * 2 * half + i] = angle;
                angles[r * 2 * half + half + i] = angle;
            }
            scale[r] = 1 + beta * (float) Math.log(1 + positions[r] / config.originalPositions());
        }
        Tensor values = Tensor.of(angles, rows, 1, config.headDim()).to(device);
        return new Tensor[] {
                values.cos().to(ScalarType.BFloat16),
                values.sin().to(ScalarType.BFloat16),
                Tensor.of(scale, rows, 1, 1).to(device).to(ScalarType.BFloat16)
        };
    }

    private Tensor rotate(Tensor x, Tensor[] rotation) {
        long half = config.headDim() / 2;
        Tensor turned = Tensor.cat(2, x.narrow(2, half, half).neg(), x.narrow(2, 0, half));
        return x.mul(rotation[0]).add(turned.mul(rotation[1]));
    }

    /** Runs one layer. Its intermediate tensors are freed on return. */
    private Tensor encode(Tensor[] w, Tensor x, Tensor[] rotation, List<Span> spans) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            x = x.add(attention(w, x, rotation, spans));
            long rows = x.size(0);
            List<Tensor> outputs = new ArrayList<>();
            for (long start = 0; start < rows; start += FFN_ROWS) {
                outputs.add(feedForward(w, x.narrow(0, start, Math.min(FFN_ROWS, rows - start))));
            }
            x = outputs.size() == 1 ? outputs.getFirst() : Tensor.cat(0, outputs.toArray(Tensor[]::new));
            x.promoteToParent();
            return x;
        } finally {
            Tensor.pop();
        }
    }

    private Tensor feedForward(Tensor[] w, Tensor x) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor h = rmsNorm(x, w[5]);
            h = h.matmul(w[6].transpose(0, 1)).silu().mul(h.matmul(w[7].transpose(0, 1)));
            Tensor out = x.add(h.matmul(w[8].transpose(0, 1)));
            out.promoteToParent();
            return out;
        } finally {
            Tensor.pop();
        }
    }

    /** The attention of the normalized states. Its intermediate tensors are freed on return. */
    private Tensor attention(Tensor[] w, Tensor x, Tensor[] rotation, List<Span> spans) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor out = attend(w, rmsNorm(x, w[0]), rotation, spans);
            out.promoteToParent();
            return out;
        } finally {
            Tensor.pop();
        }
    }

    private Tensor attend(Tensor[] w, Tensor x, Tensor[] rotation, List<Span> spans) {
        long rows = x.size(0);
        int headDim = config.headDim();
        Tensor q = x.matmul(w[1].transpose(0, 1)).reshape(rows, config.heads(), headDim);
        Tensor k = x.matmul(w[2].transpose(0, 1)).reshape(rows, config.keyValueHeads(), headDim);
        Tensor v = x.matmul(w[3].transpose(0, 1)).reshape(rows, config.keyValueHeads(), headDim);
        q = rotate(q, rotation).mul(rotation[2]);
        k = rotate(k, rotation);

        double scale = Math.pow(headDim, -0.5);
        List<Tensor> outputs = new ArrayList<>(spans.size());
        for (Span span : spans) {
            // [1, heads, rows, headDim]
            Tensor queries = q.narrow(0, span.start(), span.length()).transpose(0, 1).unsqueeze(0);
            Tensor keys = gather(k, span.keys()).transpose(0, 1).unsqueeze(0);
            Tensor values = gather(v, span.keys()).transpose(0, 1).unsqueeze(0);
            Tensor out = Tensor.scaledDotProductAttention(queries, keys, values, null, 0.0, false, scale, true);
            outputs.add(out.transpose(1, 2).reshape(span.length(), (long) config.heads() * headDim));
        }
        Tensor attended = outputs.size() == 1 ? outputs.getFirst() : Tensor.cat(0, outputs.toArray(Tensor[]::new));
        return attended.matmul(w[4].transpose(0, 1));
    }

    private static Tensor gather(Tensor x, int[][] ranges) {
        Tensor[] parts = new Tensor[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            parts[i] = x.narrow(0, ranges[i][0], ranges[i][1]);
        }
        return parts.length == 1 ? parts[0] : Tensor.cat(0, parts);
    }

    /** RMS normalization in float32, times the weight. */
    private Tensor rmsNorm(Tensor x, Tensor weight) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor values = x.to(ScalarType.Float);
            Tensor result = values.mul(values.square().mean(-1, true).add(config.eps()).rsqrt())
                    .mul(weight)
                    .to(ScalarType.BFloat16);
            result.promoteToParent();
            return result;
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public void close() {
        weights.forEach(Tensor::close);
        weights.clear();
    }
}
