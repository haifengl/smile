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
import java.util.Arrays;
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
 * Qwen3 without a cache, for reads that are answered at their last token. The
 * reads of a pass are padded on the right, which causal attention never sees.
 * Of the output head only the difference of two rows is kept.
 *
 * @author Haifeng Li
 */
class Qwen3Encoder implements AutoCloseable {
    /** The hyperparameters. */
    record Config(int vocabSize, int width, int heads, int keyValueHeads, int headDim, int ffn, int layers,
                  double eps, double theta, int positions) {
    }

    /** The rows of a pass of the feed-forward network, which bounds its memory. */
    private static final int FFN_ROWS = 4096;

    private final Config config;
    private final Device device;
    private final Tensor[][] layers;
    private final Tensor embedding;
    private final Tensor norm;
    /** The output weights of "yes" less those of "no", float32 {@code [width, 1]}. */
    private final Tensor answer;
    private final List<Tensor> weights = new ArrayList<>();

    private Qwen3Encoder(Config config, Device device, Map<String, Tensor> tensors, int yes, int no) {
        this.config = config;
        this.device = device;
        long width = config.width();
        long query = (long) config.heads() * config.headDim();
        long keyValue = (long) config.keyValueHeads() * config.headDim();
        this.embedding = take(tensors, "model.embed_tokens.weight", config.vocabSize(), width);
        this.norm = take(tensors, "model.norm.weight", width);
        // A checkpoint with tied weights has no output head.
        Tensor head = tensors.containsKey("lm_head.weight")
                ? take(tensors, "lm_head.weight", config.vocabSize(), width) : embedding;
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
                    take(tensors, p + "mlp.down_proj.weight", width, config.ffn()),
                    take(tensors, p + "self_attn.q_norm.weight", config.headDim()),
                    take(tensors, p + "self_attn.k_norm.weight", config.headDim())
            };
        }
        if (!tensors.isEmpty()) {
            throw new IllegalArgumentException("Unexpected weights: " + new TreeSet<>(tensors.keySet()));
        }
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor rows = head.indexSelect(0, Tensor.of(new int[] {yes, no}, 2).to(device)).to(ScalarType.Float);
            Tensor difference = rows.narrow(0, 0, 1).sub(rows.narrow(0, 1, 1)).reshape(width, 1);
            difference.detachFromScopes();
            this.answer = difference;
            weights.add(difference);
        } finally {
            Tensor.pop();
        }
    }

    private Tensor take(Map<String, Tensor> tensors, String name, long... shape) {
        Tensor tensor = tensors.remove(name);
        if (tensor == null || !Arrays.equals(tensor.shape(), shape)) {
            throw new IllegalArgumentException(tensor == null ? "Missing weight " + name
                    : "Wrong shape of " + name + ": " + Arrays.toString(tensor.shape()));
        }
        weights.add(tensor);
        return tensor;
    }

    /** Loads the weights of a checkpoint directory. */
    static Qwen3Encoder load(Path directory, Config config, Device device, int yes, int no) throws IOException {
        var shards = new TreeSet<String>();
        Path index = directory.resolve("model.safetensors.index.json");
        if (Files.isRegularFile(index)) {
            new ObjectMapper().readTree(index.toFile()).path("weight_map").properties()
                    .forEach(e -> shards.add(e.getValue().asString()));
        } else {
            shards.add("model.safetensors");
        }
        Map<String, Tensor> tensors = new HashMap<>();
        try {
            for (String shard : shards) {
                SafeTensors.read(directory.resolve(shard).toString(), device).tensors().forEach((name, tensor) -> {
                    tensor.detachFromScopes();
                    tensors.put(name, tensor);
                });
            }
            return new Qwen3Encoder(config, device, new HashMap<>(tensors), yes, no);
        } catch (IOException | RuntimeException e) {
            tensors.values().forEach(Tensor::close);
            throw e;
        }
    }

    /**
     * Runs one pass and returns, for each read, the logit of "yes" less the logit
     * of "no" after its last token.
     *
     * @param reads the tokens of each read.
     */
    float[] margins(List<int[]> reads) {
        int batch = reads.size();
        int length = reads.stream().mapToInt(r -> r.length).max().orElseThrow();
        int[] ids = new int[batch * length];
        int[] last = new int[batch];
        for (int i = 0; i < batch; i++) {
            int[] read = reads.get(i);
            System.arraycopy(read, 0, ids, i * length, read.length);
            last[i] = i * length + read.length - 1;
        }
        try (var guard = Tensor.noGradGuard()) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor x = embedding.indexSelect(0, Tensor.of(ids, ids.length).to(device));
                Tensor[] rotation = rotation(length);
                for (Tensor[] layer : layers) {
                    Tensor next = encode(layer, x, rotation, batch, length);
                    // Keeping the states of every layer would not fit on the device.
                    x.close();
                    x = next;
                }
                Tensor states = rmsNorm(x.indexSelect(0, Tensor.of(last, batch).to(device)), norm)
                        .to(ScalarType.Float);
                return states.matmul(answer).reshape(batch).to(Device.CPU()).floatArray();
            } finally {
                Tensor.pop();
            }
        }
    }

    /** The cosines and sines of each position, {@code [1, length, 1, headDim]}. */
    private Tensor[] rotation(int length) {
        int half = config.headDim() / 2;
        float[] angles = new float[length * config.headDim()];
        for (int i = 0; i < half; i++) {
            float frequency = 1.0f / (float) Math.pow(config.theta(), (float) (2 * i) / config.headDim());
            for (int p = 0; p < length; p++) {
                angles[p * 2 * half + i] = p * frequency;
                angles[p * 2 * half + half + i] = p * frequency;
            }
        }
        Tensor values = Tensor.of(angles, 1, length, 1, config.headDim()).to(device);
        return new Tensor[] {values.cos().to(ScalarType.BFloat16), values.sin().to(ScalarType.BFloat16)};
    }

    private Tensor rotate(Tensor x, Tensor[] rotation) {
        long half = config.headDim() / 2;
        Tensor turned = Tensor.cat(3, x.narrow(3, half, half).neg(), x.narrow(3, 0, half));
        return x.mul(rotation[0]).add(turned.mul(rotation[1]));
    }

    /** Runs one layer on {@code [batch * length, width]}. Its intermediate tensors are freed on return. */
    private Tensor encode(Tensor[] w, Tensor x, Tensor[] rotation, int batch, int length) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            x = x.add(attention(w, x, rotation, batch, length));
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

    private Tensor attention(Tensor[] w, Tensor x, Tensor[] rotation, int batch, int length) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            int headDim = config.headDim();
            Tensor h = rmsNorm(x, w[0]);
            Tensor q = h.matmul(w[1].transpose(0, 1)).reshape(batch, length, config.heads(), headDim);
            Tensor k = h.matmul(w[2].transpose(0, 1)).reshape(batch, length, config.keyValueHeads(), headDim);
            Tensor v = h.matmul(w[3].transpose(0, 1)).reshape(batch, length, config.keyValueHeads(), headDim);
            q = rotate(rmsNorm(q, w[9]), rotation).transpose(1, 2);
            k = rotate(rmsNorm(k, w[10]), rotation).transpose(1, 2);
            Tensor attended = Tensor.scaledDotProductAttention(q, k, v.transpose(1, 2), null, 0.0, true,
                    Math.pow(headDim, -0.5), true);
            Tensor out = attended.transpose(1, 2)
                    .reshape((long) batch * length, (long) config.heads() * headDim)
                    .matmul(w[4].transpose(0, 1));
            out.promoteToParent();
            return out;
        } finally {
            Tensor.pop();
        }
    }

    /** RMS normalization of the last dimension in float32, times the weight. */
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
