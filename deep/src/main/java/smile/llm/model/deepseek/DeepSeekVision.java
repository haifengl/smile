/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.deepseek;

import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

import static smile.llm.model.deepseek.Dsv.o;

/**
 * The vision tower of DeepSeek-V4.1: a ViT over the 14x14 patches of one image followed by the aligner that folds
 * 3x3 patch groups into one LLM-width embedding. A port of the checkpoint's {@code inference/vision.py}.
 *
 * <p>The ViT has {@code layers} pre-norm blocks (RMSNorm, bidirectional multi-head attention with a 2D rotary
 * embedding, SwiGLU MLP) and a final RMSNorm. Attention is full over the image's patches; the rotary embedding
 * rotates the first half of each head by the patch row and the second half by the patch column. The model is small
 * (about 0.6 GB in bf16), so a replica sits on each rank that needs one and runs plain ATen operations.
 *
 * @author Haifeng Li
 */
final class DeepSeekVision implements AutoCloseable {
    private static final double EPS = 1e-6;

    private record Block(Tensor norm1, Tensor wqkv, Tensor bqkv, Tensor wo, Tensor bo, Tensor norm2, Tensor w1,
                         Tensor w2) { }

    private final int heads;
    private final int headDim;
    private final double ropeTheta;
    private final int downsample;
    private final Tensor patchW, patchB, finalNorm;
    private final Block[] blocks;
    private final Tensor alignW1, alignB1, alignW2, alignB2;
    /** Learned embeddings of the image span delimiters, {@code [dim]} each. */
    final Tensor imageStart, imageEnd, imageNewline;

    /**
     * Loads the tower to the model's device ({@link Dsv#device()}).
     *
     * @param ck         the checkpoint.
     * @param layers     number of ViT blocks.
     * @param heads      number of attention heads.
     * @param ropeTheta  base of the rotary frequencies.
     * @param downsample the aligner's folding ratio (patches per side).
     */
    DeepSeekVision(DeepSeekCheckpoint ck, int layers, int heads, double ropeTheta, int downsample) {
        this.heads = heads;
        this.ropeTheta = ropeTheta;
        this.downsample = downsample;
        patchW = bf16(ck, "vision.patch_embed.proj.weight");
        patchB = bf16(ck, "vision.patch_embed.proj.bias");
        this.headDim = (int) (patchW.shape()[0] / heads);
        finalNorm = f32(ck, "vision.norm.weight");
        blocks = new Block[layers];
        for (int i = 0; i < layers; i++) {
            String p = "vision.blocks." + i + ".";
            blocks[i] = new Block(f32(ck, p + "norm1.weight"),
                    bf16(ck, p + "attn.wqkv.weight"), bf16(ck, p + "attn.wqkv.bias"),
                    bf16(ck, p + "attn.wo.weight"), bf16(ck, p + "attn.wo.bias"),
                    f32(ck, p + "norm2.weight"), bf16(ck, p + "mlp.w1.weight"), bf16(ck, p + "mlp.w2.weight"));
        }
        alignW1 = bf16(ck, "aligner.w1.weight");
        alignB1 = bf16(ck, "aligner.w1.bias");
        alignW2 = bf16(ck, "aligner.w2.weight");
        alignB2 = bf16(ck, "aligner.w2.bias");
        imageStart = bf16(ck, "image_start");
        imageEnd = bf16(ck, "image_end");
        imageNewline = bf16(ck, "image_newline");
    }

    private static Tensor bf16(DeepSeekCheckpoint ck, String name) {
        Tensor t = ck.dev(name).to(ScalarType.BFloat16);
        t.detachFromScopes();
        return t;
    }

    private static Tensor f32(DeepSeekCheckpoint ck, String name) {
        Tensor t = ck.dev(name).to(ScalarType.Float);
        t.detachFromScopes();
        return t;
    }

    /**
     * Runs the ViT and the aligner on one image.
     *
     * @param patches the patches {@code [nH * nW, 3, p, p]} (or already flattened {@code [nH * nW, 3 p p]}) in
     *                bf16, in row-major patch order.
     * @param nH      patch rows.
     * @param nW      patch columns.
     * @return the LLM embeddings {@code [ceil(nH / r) * ceil(nW / r), dim]} in bf16, in reading order.
     */
    Tensor encode(Tensor patches, int nH, int nW) {
        return align(vit(patches, nH, nW), nH, nW);
    }

    /** The ViT output {@code [nH * nW, vitDim]}. */
    Tensor vit(Tensor patches, int nH, int nW) {
        long n = (long) nH * nW;
        Tensor x = o("aten::linear", o("aten::reshape", patches, new long[]{n, -1}), patchW, patchB);
        Tensor[] cs = cosSin(nH, nW);
        for (Block b : blocks) {
            final Tensor in = x;
            x = Dsv.scoped(() -> block(b, in, cs[0], cs[1]));
        }
        return o("aten::mul.Tensor", finalNorm, normed(x)).to(ScalarType.BFloat16);
    }

    private static Tensor normed(Tensor x) {
        Tensor xf = DeepSeekOps.f32(x);
        Tensor var = o("aten::mean.dim", o("aten::mul.Tensor", xf, xf), new long[]{-1}, true);
        return o("aten::mul.Tensor", xf, o("aten::rsqrt", o("aten::add.Scalar", var, EPS)));
    }

    private static Tensor norm(Tensor x, Tensor w) {
        return o("aten::mul.Tensor", w, normed(x)).to(x.dtype());
    }

    private Tensor block(Block b, Tensor x, Tensor cos, Tensor sin) {
        long n = x.shape()[0];
        long dim = x.shape()[1];
        Tensor qkv = o("aten::linear", norm(x, b.norm1), b.wqkv, b.bqkv);
        Tensor q = rotary(o("aten::reshape", Dsv.narrow(qkv, 1, 0, dim), new long[]{n, heads, headDim}), cos, sin);
        Tensor k = rotary(o("aten::reshape", Dsv.narrow(qkv, 1, dim, dim), new long[]{n, heads, headDim}), cos, sin);
        Tensor v = o("aten::reshape", Dsv.narrow(qkv, 1, 2 * dim, dim), new long[]{n, heads, headDim});
        Tensor a = o("aten::scaled_dot_product_attention", o("aten::transpose.int", q, 0L, 1L),
                o("aten::transpose.int", k, 0L, 1L), o("aten::transpose.int", v, 0L, 1L), null, 0.0, false, null);
        Tensor attn = o("aten::reshape", o("aten::transpose.int", a, 0L, 1L), new long[]{n, dim});
        x = o("aten::add.Tensor", x, o("aten::linear", attn, b.wo, b.bo));
        Tensor gu = o("aten::linear", norm(x, b.norm2), b.w1);
        long inter = gu.shape()[1] / 2;
        Tensor act = o("aten::mul.Tensor", o("aten::silu", Dsv.narrow(gu, 1, 0, inter)), Dsv.narrow(gu, 1, inter, inter));
        return o("aten::add.Tensor", x, o("aten::linear", act, b.w2));
    }

    /** Rotates {@code [n, heads, headDim]} by the 2D position: float32 math, result in the input's dtype. */
    private static Tensor rotary(Tensor x, Tensor cos, Tensor sin) {
        Tensor xf = DeepSeekOps.f32(x);
        long half = xf.shape()[2] / 2;
        Tensor x1 = Dsv.narrow(xf, 2, 0, half), x2 = Dsv.narrow(xf, 2, half, half);
        Tensor r1 = o("aten::sub.Tensor", o("aten::mul.Tensor", x1, cos), o("aten::mul.Tensor", x2, sin));
        Tensor r2 = o("aten::add.Tensor", o("aten::mul.Tensor", x2, cos), o("aten::mul.Tensor", x1, sin));
        return Dsv.cat(2, r1, r2).to(x.dtype());
    }

    /** cos and sin {@code [n, 1, headDim / 2]}: the row frequencies first, then the column frequencies. */
    private Tensor[] cosSin(int nH, int nW) {
        int ropeDim = headDim / 2;
        int nf = ropeDim / 2;
        float[] freqs = new float[nH * nW * 2 * nf];
        for (int i = 0; i < nH * nW; i++) {
            int h = i / nW, w = i % nW;
            for (int j = 0; j < nf; j++) {
                // computed as the reference does: float32 inverse frequency times the integer position
                float inv = (float) (1.0 / Math.pow(ropeTheta, (2.0 * j) / ropeDim));
                freqs[(i * 2) * nf + j] = h * inv;
                freqs[(i * 2 + 1) * nf + j] = w * inv;
            }
        }
        Tensor f = Dsv.dev(Tensor.of(freqs, (long) nH * nW, 1, 2L * nf));
        Tensor cos = o("aten::cos", f), sin = o("aten::sin", f);
        cos.detachFromScopes();
        sin.detachFromScopes();
        return new Tensor[]{cos, sin};
    }

    /** Folds r x r patch groups and projects them to the LLM width. */
    private Tensor align(Tensor x, int nH, int nW) {
        long r = downsample;
        long c = x.shape()[1];
        Tensor g = o("aten::permute", o("aten::reshape", x, new long[]{nH, nW, c}), new long[]{2, 0, 1});
        long padW = Math.floorMod(-nW, r), padH = Math.floorMod(-nH, r);
        g = o("aten::constant_pad_nd", g, new long[]{0, padW, 0, padH}, 0.0);
        Tensor cols = o("aten::im2col", o("aten::unsqueeze", g, 0L), new long[]{r, r}, new long[]{1, 1},
                new long[]{0, 0}, new long[]{r, r});
        Tensor rows = o("aten::transpose.int", o("aten::squeeze.dim", cols, 0L), 0L, 1L).contiguous();
        Tensor h = o("aten::gelu", o("aten::linear", rows, alignW1, alignB1), "none");
        return o("aten::linear", h, alignW2, alignB2);
    }

    @Override
    public void close() {
    }
}
