/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.ocr.model.minicpmocr;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import smile.deep.activation.GELU;
import smile.deep.tensor.Device;
import smile.deep.tensor.Index;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * The vision encoder and projector of MiniCPM-OCR: a ViT whose patches attend
 * within their own image or tile, followed by a merger that turns each block of
 * 2 by 2 patches into one embedding of the language model. The {@code 16x}
 * window merger of the checkpoint is not used. Norms run in float32.
 *
 * @author Haifeng Li
 */
class VisionTower implements AutoCloseable {
    static final int WIDTH = 1152;
    private static final int HEADS = 16;
    private static final int FFN = 4304;
    private static final int LAYERS = 27;
    /** The side of the square table of position embeddings. */
    private static final int POSITIONS = 70;
    private static final double EPS = 1E-6;
    private static final String VISION = "model.vision_tower.";
    private static final String MERGER = "model.merger.mlp.0.";

    private record Linear(Tensor weight, Tensor bias) {
        Tensor apply(Tensor x) {
            return x.matmul(weight).add(bias);
        }
    }

    private record Norm(Tensor weight, Tensor bias) {}

    private record Layer(Norm norm1, Linear q, Linear k, Linear v, Linear out, Norm norm2, Linear fc1, Linear fc2) {}

    private final Device device;
    private final ScalarType dtype;
    private final List<Tensor> weights = new ArrayList<>();
    private final Linear patch;
    private final Tensor positions;
    private final Layer[] layers = new Layer[LAYERS];
    private final Norm postNorm;
    private final Norm mergerNorm;
    private final Linear merger1;
    private final Linear merger2;

    /**
     * Loads the weights.
     *
     * @param file the safetensors file of the checkpoint.
     * @param hidden the width of the language model.
     * @param device the device.
     * @param dtype the dtype of the matrix products.
     * @throws IOException if a weight is missing, has another shape, or is not used.
     */
    VisionTower(String file, int hidden, Device device, ScalarType dtype) throws IOException {
        this.device = device;
        this.dtype = dtype;
        List<String> names = SafeTensors.listTensors(file).stream()
                .filter(name -> name.startsWith(VISION) && !name.startsWith(VISION + "vit_merger.")
                        || name.startsWith("model.merger."))
                .toList();
        Map<String, Tensor> tensors = SafeTensors.read(file, Device.CPU(), names).tensors();
        try (var guard = Tensor.noGradGuard()) {
            var take = new Loader(tensors);
            Tensor conv = take.raw(VISION + "embeddings.patch_embedding.weight", WIDTH, 3, 14, 14);
            patch = new Linear(take.keep(conv.reshape(WIDTH, 588).transpose(0, 1).contiguous()),
                    take.weight(VISION + "embeddings.patch_embedding.bias", WIDTH));
            positions = take.weight(VISION + "embeddings.position_embedding.weight", POSITIONS * POSITIONS, WIDTH);
            for (int i = 0; i < LAYERS; i++) {
                String p = VISION + "encoder.layers." + i + ".";
                layers[i] = new Layer(
                        take.norm(p + "layer_norm1", WIDTH),
                        take.linear(p + "self_attn.q_proj", WIDTH, WIDTH),
                        take.linear(p + "self_attn.k_proj", WIDTH, WIDTH),
                        take.linear(p + "self_attn.v_proj", WIDTH, WIDTH),
                        take.linear(p + "self_attn.out_proj", WIDTH, WIDTH),
                        take.norm(p + "layer_norm2", WIDTH),
                        take.linear(p + "mlp.fc1", FFN, WIDTH),
                        take.linear(p + "mlp.fc2", WIDTH, FFN));
            }
            postNorm = take.norm(VISION + "post_layernorm", WIDTH);
            mergerNorm = take.norm(MERGER + "pre_norm", 4 * WIDTH);
            merger1 = take.linear(MERGER + "linear_1", 4 * WIDTH, 4 * WIDTH);
            merger2 = take.linear(MERGER + "linear_2", hidden, 4 * WIDTH);
            if (take.used.size() != tensors.size()) {
                var unused = new HashSet<>(tensors.keySet());
                unused.removeAll(take.used);
                throw new IOException("Unused vision weights: " + unused);
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        } finally {
            tensors.values().forEach(Tensor::close);
        }
    }

    private class Loader {
        private final Map<String, Tensor> tensors;
        final Set<String> used = new HashSet<>();

        Loader(Map<String, Tensor> tensors) {
            this.tensors = tensors;
        }

        Tensor raw(String name, long... shape) throws IOException {
            Tensor tensor = tensors.get(name);
            if (tensor == null || !Arrays.equals(tensor.shape(), shape)) {
                throw new IOException(tensor == null ? "Missing weight " + name
                        : "Wrong shape of " + name + ": " + Arrays.toString(tensor.shape()));
            }
            used.add(name);
            return tensor;
        }

        Tensor keep(Tensor tensor) {
            Tensor moved = tensor.to(device, dtype);
            moved.detachFromScopes();
            weights.add(moved);
            return moved;
        }

        Tensor weight(String name, long... shape) throws IOException {
            return keep(raw(name, shape).copy());
        }

        Norm norm(String name, long width) throws IOException {
            return new Norm(weight(name + ".weight", width), weight(name + ".bias", width));
        }

        /** The weight, stored as {@code [out, in]}, is turned around for a matmul. */
        Linear linear(String name, long out, long in) throws IOException {
            Tensor turned = raw(name + ".weight", out, in).transpose(0, 1).contiguous();
            return new Linear(keep(turned), weight(name + ".bias", out));
        }
    }

    /**
     * Encodes the images and tiles of a prompt.
     *
     * @param pixels the patches {@code [patches, 588]}.
     * @param sizes the {@code {height, width}} in patches of each image or tile.
     * @return the embeddings {@code [patches / 4, hidden]}, owned by the caller.
     */
    Tensor forward(Tensor pixels, int[][] sizes) {
        try (var guard = Tensor.noGradGuard(); AutoScope scope = new AutoScope()) {
            Tensor.push(scope);
            try {
                Tensor x = patch.apply(pixels.to(device, dtype));
                try (var ids = Index.of(positionIds(sizes))) {
                    x = x.add(positions.get(ids));
                }
                for (Layer layer : layers) {
                    x = encode(layer, x, sizes);
                }
                x = norm(x, postNorm);
                Tensor order = Tensor.of(mergeOrder(sizes), x.shape()[0]).to(device);
                x = x.indexSelect(0, order).reshape(-1, 4 * WIDTH);
                x = new GELU(false).forward(merger1.apply(norm(x, mergerNorm)).to(ScalarType.Float)).to(dtype);
                Tensor result = merger2.apply(x);
                result.detachFromScopes();
                return result;
            } finally {
                Tensor.pop();
            }
        }
    }

    private Tensor encode(Layer layer, Tensor x, int[][] sizes) {
        try (AutoScope scope = new AutoScope()) {
            Tensor.push(scope);
            try {
                x = x.add(attention(layer, norm(x, layer.norm1()), sizes));
                Tensor h = layer.fc1().apply(norm(x, layer.norm2()));
                x = x.add(layer.fc2().apply(gelu(h)));
                // Keep the result when the activations of the layer are freed.
                return x.promoteToParent();
            } finally {
                Tensor.pop();
            }
        }
    }

    /** Attention within each image or tile; neighbours of equal size run as one batch. */
    private Tensor attention(Layer layer, Tensor x, int[][] sizes) {
        Tensor q = layer.q().apply(x);
        Tensor k = layer.k().apply(x);
        Tensor v = layer.v().apply(x);
        List<Tensor> outputs = new ArrayList<>();
        int at = 0;
        for (int i = 0; i < sizes.length; ) {
            int length = sizes[i][0] * sizes[i][1];
            int count = 1;
            while (i + count < sizes.length && sizes[i + count][0] * sizes[i + count][1] == length) {
                count++;
            }
            var rows = Index.slice(at, at + count * length);
            Tensor attended = Tensor.scaledDotProductAttention(split(q.get(rows), count, length),
                    split(k.get(rows), count, length), split(v.get(rows), count, length),
                    null, 0.0, false, null, false);
            outputs.add(attended.transpose(1, 2).reshape((long) count * length, WIDTH));
            at += count * length;
            i += count;
        }
        Tensor joined = outputs.size() == 1 ? outputs.getFirst() : Tensor.cat(0, outputs.toArray(Tensor[]::new));
        return layer.out().apply(joined);
    }

    private static Tensor split(Tensor x, int count, int length) {
        return x.reshape(count, length, HEADS, WIDTH / HEADS).transpose(1, 2);
    }

    private Tensor norm(Tensor x, Norm norm) {
        Tensor values = x.to(ScalarType.Float);
        Tensor centered = values.sub(values.mean(-1, true));
        return centered.mul(centered.pow(2).mean(-1, true).add(EPS).pow(-0.5))
                .mul(norm.weight().to(ScalarType.Float))
                .add(norm.bias().to(ScalarType.Float))
                .to(dtype);
    }

    /** GELU with the tanh approximation, computed in float32. */
    private Tensor gelu(Tensor x) {
        Tensor values = x.to(ScalarType.Float);
        Tensor inner = values.add(values.pow(3).mul(0.044715)).mul(Math.sqrt(2 / Math.PI));
        return values.mul(inner.tanh().add(1.0)).mul(0.5).to(dtype);
    }

    /** The entry of the position table nearest to each patch. */
    static int[] positionIds(int[][] sizes) {
        float[] boundaries = new float[POSITIONS - 1];
        // Some grid coordinates fall exactly on a boundary, so the last bit decides their
        // bucket. Round as transformers does on CUDA: torch.arange steps by a float32, and
        // a division by a scalar multiplies by the float32 reciprocal.
        float step = (float) (1.0 / POSITIONS);
        for (int i = 0; i < boundaries.length; i++) {
            boundaries[i] = (float) (step + (double) i * step);
        }
        int[] ids = new int[Arrays.stream(sizes).mapToInt(s -> s[0] * s[1]).sum()];
        int at = 0;
        for (int[] size : sizes) {
            for (int row = 0; row < size[0]; row++) {
                int y = bucket(boundaries, row * (1.0f / size[0]));
                for (int column = 0; column < size[1]; column++) {
                    ids[at++] = y * POSITIONS + bucket(boundaries, column * (1.0f / size[1]));
                }
            }
        }
        return ids;
    }

    /** The number of boundaries at or below a value. */
    private static int bucket(float[] boundaries, float value) {
        int i = 0;
        while (i < boundaries.length && boundaries[i] <= value) {
            i++;
        }
        return i;
    }

    /** The patches in the order in which each block of 2 by 2 is contiguous. */
    static int[] mergeOrder(int[][] sizes) {
        int[] order = new int[Arrays.stream(sizes).mapToInt(s -> s[0] * s[1]).sum()];
        int at = 0;
        int start = 0;
        for (int[] size : sizes) {
            int width = size[1];
            for (int row = 0; row < size[0]; row += 2) {
                for (int column = 0; column < width; column += 2) {
                    int first = start + row * width + column;
                    order[at++] = first;
                    order[at++] = first + 1;
                    order[at++] = first + width;
                    order[at++] = first + width + 1;
                }
            }
            start += size[0] * width;
        }
        return order;
    }

    @Override
    public void close() {
        weights.forEach(Tensor::close);
        weights.clear();
    }
}
