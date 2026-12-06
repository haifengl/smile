/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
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
package smile.llm.model.qwen4;

import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import static smile.llm.model.qwen4.Qx.*;

/**
 * Gated hyper-connection: the residual stream has {@code hc} branches of the hidden size; {@link #mix} turns it into the
 * input of a block with a per-branch Gemma RMS norm and a low-rank sigmoid gate, {@link #combine} adds the block output
 * back to every branch with a learned per-branch factor.
 */
final class Qwen4Hc {
    private final int hc;
    private final int dim;
    private final double eps;
    private final Tensor normW;
    private final Tensor down;
    private final Tensor up;
    private final Tensor inject;

    /** The normalised stream and the block input. */
    record Mixed(Tensor block, Tensor normed) { }

    Qwen4Hc(DeepSeekCheckpoint ck, String prefix, Qwen4ModelArgs args, boolean withCombine) {
        this.hc = args.hcCount();
        this.dim = args.dim();
        this.eps = args.normEps();
        this.normW = gemmaWeight(ck, prefix + "hc_norm.weight");
        this.down = load(ck, prefix + "input_mix_weight_down.weight");
        this.up = load(ck, prefix + "input_mix_weight_up.weight");
        this.inject = withCombine ? load(ck, prefix + "block_inject_weight.weight") : null;
    }

    /**
     * Mixes the branches.
     *
     * @param x the stream {@code [T, hc * dim]} (bfloat16).
     * @return the block input {@code [T, dim]} and the normalised stream.
     */
    Mixed mix(Tensor x) {
        long t = x.size(0);
        Tensor n = gemmaRms(x, normW, eps, dim);                                             // [T, hc*dim]
        Tensor g1 = silu(o("aten::div.Scalar", linear(n, down), (double) hc));               // [T, rank]
        Tensor g2 = reshape(sigmoid(linear(g1, up)), t, hc, dim);
        Tensor mixed = o("aten::mean.dim", mul(g2, reshape(n, t, hc, dim)), new long[]{1}, false);
        return new Mixed(mixed, n);
    }

    /**
     * Adds a block output to every branch.
     *
     * @param x        the stream {@code [T, hc * dim]}.
     * @param blockOut the block output {@code [T, dim]}.
     * @param normed   the normalised stream of the paired {@link #mix}.
     * @return the new stream.
     */
    Tensor combine(Tensor x, Tensor blockOut, Tensor normed) {
        long t = x.size(0);
        Tensor inj = o("aten::mul.Scalar", sigmoid(o("aten::div.Scalar", linear(normed, inject), (double) hc)), 2.0);   // [T, hc]
        Tensor out = add(reshape(x, t, hc, dim), mul(reshape(blockOut, t, 1, dim), reshape(inj, t, hc, 1)));
        return reshape(out, t, (long) hc * dim);
    }
}
