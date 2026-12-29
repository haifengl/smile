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

import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.torch.Native;

import static smile.llm.model.mistral.Mx.*;

/**
 * The routed experts one rank owns, run by the Marlin MoE kernel on the checkpoint's MXFP4 weights in the NVFP4
 * layout: weight-only fp4 with bfloat16 activations, which needs no FP8 or FP4 tensor cores and so runs on A100.
 *
 * <p>NVFP4 scales are E4M3 numbers, one per 16 inputs, with one float global scale per matrix. Only normal E4M3
 * powers of two are produced, which span 15 powers: each matrix's largest E8M0 scale maps to 2^8 and scales more
 * than 14 powers of two below it become zero. Some matrices span far more; the flushed weights are below 2^-15 of
 * the largest scale and the model's output stays within its own bf16 rounding noise (measured, see
 * {@code halo/docs/design/llm/MISTRAL5.md}).
 *
 * @author Haifeng Li
 */
final class Mistral5MarlinExperts {
    /** Experts repacked at a time, which bounds the scratch memory. */
    private static final int CHUNK = 16;
    private final Mistral5ModelArgs args;
    private final int first;
    private final int local;
    private Tensor w1q, w1s, w1g, w2q, w2s, w2g;

    Mistral5MarlinExperts(DeepSeekCheckpoint ck, String prefix, Mistral5ModelArgs args, Device device,
                          Mistral5Parallel par) {
        this.args = args;
        this.local = par.share(args.experts());
        this.first = par.rank() * local;
        Tensor[] out = new Tensor[6];
        for (int from = 0; from < local; from += CHUNK) {
            int start = from;
            int n = Math.min(CHUNK, local - from);
            scopedAll(() -> {
                Tensor[] a = repack(ck, prefix + ".w1", first + start, n, device);
                Tensor[] b = repack(ck, prefix + ".w2", first + start, n, device);
                Tensor[] piece = {a[0], a[1], a[2], b[0], b[1], b[2]};
                for (int i = 0; i < piece.length; i++) {
                    if (out[i] == null) {
                        long[] shape = piece[i].shape().clone();
                        shape[0] = local;
                        out[i] = keep(o("aten::new_empty", piece[i], shape));
                    }
                    Native.copy_(narrow(out[i], 0, start, n), piece[i]);
                }
                return new Tensor[0];
            });
        }
        w1q = out[0];
        w1s = out[1];
        w1g = out[2];
        w2q = out[3];
        w2s = out[4];
        w2g = out[5];
    }

    /** One matrix of {@code n} experts as {packed weights, scales, global scales} in the Marlin layout. */
    private static Tensor[] repack(DeepSeekCheckpoint ck, String suffix, int from, int n, Device device) {
        int split = suffix.lastIndexOf('.');
        String prefix = suffix.substring(0, split);
        String name = suffix.substring(split);
        Tensor[] weights = new Tensor[n];
        Tensor[] scales = new Tensor[n];
        float[] global = new float[n];
        for (int i = 0; i < n; i++) {
            String p = prefix + "." + (from + i) + name;
            weights[i] = ck.get(p + ".weight");
            Tensor exponent = ck.get(p + ".weight_scale").to(ScalarType.Int32);   // biased: 2^(e - 127)
            long max = o("aten::max", exponent).longValue();
            int shift = 8 - (int) (max - 127);
            global[i] = (float) Math.scalb(1.0, shift);
            scales[i] = toE4m3(exponent, shift);
        }
        Tensor w = stack(0, weights).to(device);
        Tensor s = stack(0, scales).to(device);
        Tensor[] repacked = Native.marlinNvfp4RepackScalesStack(s, Tensor.of(global, n).to(device));
        return new Tensor[]{Native.marlinNvfp4RepackWeightStack(w), repacked[0], repacked[1]};
    }

    /**
     * E8M0 biased exponents {@code [N, K/32]} to E4M3 powers of two {@code [N, K/16]} times {@code 2^shift}; values
     * below the smallest normal become zero. An E4M3 power of two {@code 2^j} has exponent field {@code j + 7}.
     */
    static Tensor toE4m3(Tensor exponent, int shift) {
        Tensor j = o("aten::add.Scalar", exponent, (long) (shift - 127));
        Tensor field = o("aten::mul.Scalar", o("aten::add.Scalar", j, 7L), 8L);
        field = o("aten::masked_fill.Scalar", field, o("aten::lt.Scalar", j, -6L), 0L);
        Tensor bytes = o("aten::repeat_interleave.self_int", field.to(ScalarType.UInt8), 2L, 1L);
        return o("aten::view.dtype", bytes, ScalarType.Float8e4m3fn);
    }

    /** The Marlin MoE block size: small enough to limit padding, as chosen by vLLM. */
    private int blockSize(long tokens) {
        int block = 8;
        for (int candidate : new int[]{8, 16, 32, 48, 64}) {
            block = candidate;
            if ((double) tokens * args.expertsPerToken() / args.experts() / candidate < 0.9) {
                break;
            }
        }
        return block;
    }

    /**
     * This rank's share of the routed output.
     *
     * @param latent  {@code [T, latent]} bfloat16.
     * @param ids     {@code [T, k]} int64 chosen experts (global ids).
     * @param weights {@code [T, k]} float32 combine weights.
     * @return {@code [T, latent]} float32; assignments to experts of other ranks contribute zero.
     */
    Tensor forward(Tensor latent, Tensor ids, Tensor weights) {
        long t = latent.size(0);
        int k = args.expertsPerToken();
        Tensor x = o("aten::contiguous", latent);
        Tensor index = o("aten::contiguous", ids);
        Tensor w = o("aten::contiguous", weights);
        int block = blockSize(t);
        Tensor align = Native.moeAlignBlockSize(index, first, local, block);
        Tensor h = Native.marlinMoeNvfp4Gemm(x, w1q, w1s, w1g, align, w, block, k, false);
        h = o("aten::contiguous", activation(h, args.activationClamp()));
        Tensor y = Native.marlinMoeNvfp4Gemm(h, w2q, w2s, w2g, align, w, block, 1, true);
        return o("aten::sum.dim_IntList", f32(reshape(y, t, k, x.size(1))), new long[]{1}, false);
    }
}
