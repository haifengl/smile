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
package smile.llm.model.mistral;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;

import static smile.llm.model.mistral.Mx.*;

/**
 * The Pixtral vision encoder of Mistral 5 with its patch merger and adapter: pre-norm transformer layers with 2D
 * rotary positions and full attention within an image; 2x2 patches merge into one token of the text width.
 *
 * <p>It computes in float32: in bfloat16 the features of a large image are 4-9% off (relative L2, also in the
 * PyTorch reference), with single tokens far more. The weights stay in bfloat16, which holds them exactly, and are
 * widened as each layer uses them.
 *
 * @author Haifeng Li
 */
final class Mistral5Vision implements AutoCloseable {
    private static final double EPS = 1e-5;

    /** The weights of one layer. */
    private record Layer(Tensor attentionNorm, Tensor q, Tensor k, Tensor v, Tensor o,
                         Tensor ffnNorm, Tensor w1, Tensor w2, Tensor w3) { }

    private final Device device;
    private final int patch, merge, heads;
    private final double theta;
    private final List<Tensor> weights = new ArrayList<>();
    private final Layer[] layers;
    private final Tensor conv, preNorm, mergerNorm, merger, adapterIn, adapterOut;

    /**
     * Loads the tower.
     *
     * @param dir    the checkpoint.
     * @param params the {@code vision_encoder} object of {@code params.json}.
     * @param device where it runs.
     */
    Mistral5Vision(Path dir, Mistral5ModelArgs.Vision params, Device device) throws IOException {
        this.device = device;
        this.patch = params.patchSize();
        this.merge = params.mergeSize();
        this.heads = params.heads();
        this.theta = params.ropeTheta();
        this.layers = new Layer[params.layers()];
        var ck = new DeepSeekCheckpoint(dir, "consolidated.safetensors.index.json");
        Mx.OWNED.set(weights);
        boolean loaded = false;
        try {
            Tensor kernel = weight(ck, "vision_encoder.patch_conv.weight", device);
            conv = scoped(() -> reshape(kernel, kernel.size(0), -1));
            preNorm = weight(ck, "vision_encoder.ln_pre.weight", device);
            for (int i = 0; i < layers.length; i++) {
                String p = "vision_encoder.transformer.layers." + i + ".";
                layers[i] = new Layer(weight(ck, p + "attention_norm.weight", device),
                        weight(ck, p + "attention.wq.weight", device), weight(ck, p + "attention.wk.weight", device),
                        weight(ck, p + "attention.wv.weight", device), weight(ck, p + "attention.wo.weight", device),
                        weight(ck, p + "ffn_norm.weight", device), weight(ck, p + "feed_forward.w1.weight", device),
                        weight(ck, p + "feed_forward.w2.weight", device), weight(ck, p + "feed_forward.w3.weight", device));
            }
            mergerNorm = weight(ck, "pre_mm_projector_norm.weight", device);
            merger = weight(ck, "patch_merger.merging_layer.weight", device);
            adapterIn = weight(ck, "vision_language_adapter.w_in.weight", device);
            adapterOut = weight(ck, "vision_language_adapter.w_out.weight", device);
            loaded = true;
        } finally {
            Mx.OWNED.remove();
            ck.close();
            if (!loaded) {
                weights.forEach(Tensor::close);
            }
        }
    }

    /**
     * Encodes one image.
     *
     * @return {@code [gridWidth * gridHeight, dim]} bfloat16 on the tower's device; the caller's scope owns it.
     */
    Tensor encode(Mistral5ImageProcessor.Pixels image) {
        int ph = image.height() / patch;
        int pw = image.width() / patch;
        return scopedAll(() -> {
            // [3, H, W] to one row per patch, the channels and pixels in the order of the convolution kernel
            Tensor pixels = Tensor.of(image.pixels(), 3, ph, patch, pw, patch).to(device);
            Tensor rows = o("aten::permute", pixels, new long[]{1, 3, 0, 2, 4});
            Tensor x = linear(reshape(o("aten::contiguous", rows), (long) ph * pw, 3L * patch * patch), f32(conv));
            x = norm(x, preNorm);
            Tensor[] rotation = rotation(ph, pw, (int) (x.size(1) / heads));
            for (Layer layer : layers) {
                Tensor in = x;
                x = scopedAll(() -> new Tensor[]{block(layer, in, rotation)})[0];
                in.close();
            }
            x = norm(x, mergerNorm);
            long dim = x.size(1);
            // merge x merge patches to one token, channel-major like torch's unfold
            Tensor grid = reshape(x, ph / merge, merge, pw / merge, merge, dim);
            Tensor merged = o("aten::contiguous", o("aten::permute", grid, new long[]{0, 2, 4, 1, 3}));
            x = linear(reshape(merged, (long) (ph / merge) * (pw / merge), dim * merge * merge), f32(merger));
            x = o("aten::gelu", linear(x, f32(adapterIn)), "tanh");
            return new Tensor[]{bf16(linear(x, f32(adapterOut)))};
        })[0];
    }

    /** RMSNorm in float32. */
    private static Tensor norm(Tensor x, Tensor weight) {
        Tensor variance = o("aten::mean.dim", mul(x, x), new long[]{-1}, true);
        return mul(mul(x, o("aten::rsqrt", add(variance, EPS))), f32(weight));
    }

    /** The cosines and sines of the patches' row and column angles, each {@code [patches, 1, headDim / 2]}. */
    private Tensor[] rotation(int ph, int pw, int headDim) {
        int half = headDim / 2;
        float[] cos = new float[ph * pw * half];
        float[] sin = new float[ph * pw * half];
        for (int row = 0; row < ph; row++) {
            for (int col = 0; col < pw; col++) {
                for (int i = 0; i < half; i++) {
                    // the first half of the pairs turns with the row, the second with the column
                    boolean byRow = i < half / 2;
                    int f = byRow ? 2 * i : 2 * (i - half / 2) + 1;
                    float angle = (byRow ? row : col) * (1.0f / (float) Math.pow(theta, 2.0 * f / headDim));
                    int at = (row * pw + col) * half + i;
                    cos[at] = (float) Math.cos(angle);
                    sin[at] = (float) Math.sin(angle);
                }
            }
        }
        return new Tensor[]{Tensor.of(cos, (long) ph * pw, 1, half).to(device),
                Tensor.of(sin, (long) ph * pw, 1, half).to(device)};
    }

    private Tensor block(Layer layer, Tensor x, Tensor[] rotation) {
        long n = x.size(0);
        long dim = x.size(1);
        long headDim = dim / heads;
        Tensor h = norm(x, layer.attentionNorm);
        Tensor q = rotate(reshape(linear(h, f32(layer.q)), n, heads, headDim), rotation);
        Tensor k = rotate(reshape(linear(h, f32(layer.k)), n, heads, headDim), rotation);
        Tensor v = reshape(linear(h, f32(layer.v)), n, heads, headDim);
        Tensor a = o("aten::scaled_dot_product_attention", o("aten::transpose.int", q, 0L, 1L),
                o("aten::transpose.int", k, 0L, 1L), o("aten::transpose.int", v, 0L, 1L), null, 0.0, false, null);
        a = reshape(o("aten::contiguous", o("aten::transpose.int", a, 0L, 1L)), n, dim);
        x = add(x, linear(a, f32(layer.o)));
        h = norm(x, layer.ffnNorm);
        return add(x, linear(mul(silu(linear(h, f32(layer.w1))), linear(h, f32(layer.w3))), f32(layer.w2)));
    }

    /** Turns each pair of {@code [patches, heads, headDim]} by its patch's angles. */
    private static Tensor rotate(Tensor t, Tensor[] rotation) {
        long n = t.size(0);
        long heads = t.size(1);
        Tensor pairs = reshape(t, n, heads, t.size(2) / 2, 2);
        Tensor re = select(pairs, 3, 0);
        Tensor im = select(pairs, 3, 1);
        Tensor turned = stack(-1, sub(mul(re, rotation[0]), mul(im, rotation[1])),
                add(mul(re, rotation[1]), mul(im, rotation[0])));
        return reshape(turned, n, heads, t.size(2));
    }

    @Override
    public void close() {
        weights.forEach(Tensor::close);
        weights.clear();
    }
}
