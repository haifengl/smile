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

import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.llm.model.qwen.GatedDeltaRule;
import static smile.llm.model.qwen4.Qx.*;

/** The Gated DeltaNet layer (the Qwen3.5 linear attention) for one request at a time. */
final class Qwen4Gdn {
    private final Qwen4ModelArgs args;
    private final int keyDim;
    private final int valueDim;
    private final int convDim;
    private final Tensor inProjQkv;
    private final Tensor inProjZ;
    private final Tensor inProjA;
    private final Tensor inProjB;
    private final Tensor outProj;
    private final Tensor convWeight;      // [convDim, kernel]
    private final Tensor aLog;            // float [Hv]
    private final Tensor dtBias;          // float [Hv]
    private final Tensor normWeight;      // float [Dv]

    /** The recurrent state of one request. */
    static final class State {
        final Tensor conv;                // [1, convDim, kernel-1] bfloat16
        final Tensor recurrent;           // [1, Hv, Dk, Dv] float32

        State(Tensor conv, Tensor recurrent) {
            this.conv = conv;
            this.recurrent = recurrent;
        }

        void close() {
            conv.close();
            recurrent.close();
        }
    }

    Qwen4Gdn(DeepSeekCheckpoint ck, String prefix, Qwen4ModelArgs args) {
        this.args = args;
        this.keyDim = args.linearKeyHeads() * args.linearKeyDim();
        this.valueDim = args.linearValueHeads() * args.linearValueDim();
        this.convDim = 2 * keyDim + valueDim;
        String p = prefix + "linear_attn.";
        this.inProjQkv = load(ck, p + "in_proj_qkv.weight");
        this.inProjZ = load(ck, p + "in_proj_z.weight");
        this.inProjA = load(ck, p + "in_proj_a.weight");
        this.inProjB = load(ck, p + "in_proj_b.weight");
        this.outProj = load(ck, p + "out_proj.weight");
        this.convWeight = keep(reshape(ck.get(p + "conv1d.weight").to(device()), convDim, args.convKernel()));
        this.aLog = keep(f32(ck.get(p + "A_log").to(device())));
        this.dtBias = keep(f32(ck.get(p + "dt_bias").to(device())));
        this.normWeight = keep(f32(ck.get(p + "norm.weight").to(device())));
    }

    /** {@code SMILE_QWEN4_GDN_UNFUSED=1} runs the decode token through the generic operators. */
    static volatile boolean fusedDecode = System.getenv("SMILE_QWEN4_GDN_UNFUSED") == null;
    private Tensor convWeightF;

    /** One token: the fused conv + gates + recurrent kernel, the fused gated norm; {@code null} when unsupported. */
    private Tensor decodeFused(Tensor x, State st) {
        if (!smile.torch.Native.hasGatedDeltaDecodeFused()) {
            return null;
        }
        if (convWeightF == null) {
            convWeightF = keep(f32(convWeight));
        }
        int hk = args.linearKeyHeads();
        int hv = args.linearValueHeads();
        int dk = args.linearKeyDim();
        int dv = args.linearValueDim();
        Tensor mixedRaw = linear(x, inProjQkv);                                              // [1, convDim]
        Tensor z = linear(x, inProjZ);                                                       // [1, valueDim]
        Tensor[] ab = smile.torch.Native.gemv2(x, inProjA, inProjB);
        Tensor a = ab != null ? ab[0] : linear(x, inProjA);
        Tensor b = ab != null ? ab[1] : linear(x, inProjB);
        Tensor core = smile.torch.Native.gatedDeltaDecodeFused(contiguous(mixedRaw), st.conv, convWeightF,
                contiguous(a), contiguous(b), aLog, dtBias, st.recurrent, hk, hv, dk, dv);
        if (core == null) {
            return null;
        }
        Tensor gated = smile.torch.Native.q4GdnGatedNorm(core, reshape(z, (long) hv, dv), normWeight, args.normEps());
        if (gated == null) {
            return null;
        }
        return linear(reshape(gated, 1, valueDim), outProj);
    }

    /**
     * One token of several requests: the projections, the conv + gates + recurrent kernel and the gated norm run over all
     * rows; the states of the requests are gathered into one batch and written back.
     *
     * @param x   the block inputs {@code [B, dim]}.
     * @param sts the states of the B requests (updated).
     * @return {@code [B, dim]}, or {@code null} when unsupported (nothing modified).
     */
    Tensor decodeBatch(Tensor x, State[] sts) {
        if (!smile.torch.Native.hasGatedDeltaDecodeFused() || x.dtype() != ScalarType.BFloat16) {
            return null;
        }
        if (convWeightF == null) {
            convWeightF = keep(f32(convWeight));
        }
        int b = sts.length;
        int hk = args.linearKeyHeads();
        int hv = args.linearValueHeads();
        int dk = args.linearKeyDim();
        int dv = args.linearValueDim();
        Tensor mixedRaw = linear(x, inProjQkv);                                              // [B, convDim]
        Tensor z = linear(x, inProjZ);                                                       // [B, valueDim]
        Tensor[] ab = b <= 8 ? smile.torch.Native.gemv2(x, inProjA, inProjB) : null;
        Tensor a = ab != null ? ab[0] : linear(x, inProjA);
        Tensor bb = ab != null ? ab[1] : linear(x, inProjB);
        Tensor[] convs = new Tensor[b];
        Tensor[] recs = new Tensor[b];
        for (int i = 0; i < b; i++) {
            convs[i] = sts[i].conv;
            recs[i] = sts[i].recurrent;
        }
        Tensor conv = cat(0, convs);                                                         // [B, convDim, K-1]
        Tensor rec = cat(0, recs);                                                           // [B, Hv, Dk, Dv]
        Tensor core = smile.torch.Native.gatedDeltaDecodeFused(contiguous(mixedRaw), conv, convWeightF,
                contiguous(a), contiguous(bb), aLog, dtBias, rec, hk, hv, dk, dv);
        if (core == null) {
            return null;
        }
        for (int i = 0; i < b; i++) {
            smile.torch.Native.copy_(sts[i].conv, narrow(conv, 0, i, 1));
            smile.torch.Native.copy_(sts[i].recurrent, narrow(rec, 0, i, 1));
        }
        Tensor gated = smile.torch.Native.q4GdnGatedNorm(core, reshape(z, (long) b * hv, dv), normWeight, args.normEps());
        if (gated == null) {
            return null;
        }
        return linear(reshape(gated, b, valueDim), outProj);
    }

    /** Checkpoint buffers for a window of {@code rows} tokens: the conv and recurrent state after every row. */
    Tensor[][] newCheckpoints(int rows) {
        var bf = new Tensor.Options().dtype(ScalarType.BFloat16).device(device());
        var fl = new Tensor.Options().dtype(ScalarType.Float).device(device());
        return new Tensor[][]{
                {keep(Tensor.zeros(bf, rows, convDim, args.convKernel() - 1))},
                {keep(Tensor.zeros(fl, rows, args.linearValueHeads(), args.linearKeyDim(), args.linearValueDim()))}};
    }

    /**
     * {@code R} consecutive tokens of one request: the projections and the output norm run over the rows, the fused conv +
     * recurrent core runs row by row on the state, which is saved after every row.
     *
     * @param x    the block inputs {@code [R, dim]}.
     * @param st   the state (advanced by all R rows).
     * @param ckpt {@code newCheckpoints(R)}: the state after row {@code r} is written to row {@code r}.
     * @return {@code [R, dim]}, or {@code null} when unsupported.
     */
    Tensor window(Tensor x, State st, Tensor[][] ckpt) {
        if (!smile.torch.Native.hasGatedDeltaDecodeFused() || x.dtype() != ScalarType.BFloat16) {
            return null;
        }
        if (convWeightF == null) {
            convWeightF = keep(f32(convWeight));
        }
        int r = (int) x.size(0);
        int hk = args.linearKeyHeads();
        int hv = args.linearValueHeads();
        int dk = args.linearKeyDim();
        int dv = args.linearValueDim();
        Tensor mixedRaw = contiguous(linear(x, inProjQkv));                                  // [R, convDim]
        Tensor z = linear(x, inProjZ);                                                       // [R, valueDim]
        Tensor[] ab = r <= 8 ? smile.torch.Native.gemv2(x, inProjA, inProjB) : null;
        Tensor a = contiguous(ab != null ? ab[0] : linear(x, inProjA));
        Tensor b = contiguous(ab != null ? ab[1] : linear(x, inProjB));
        Tensor[] cores = new Tensor[r];
        for (int i = 0; i < r; i++) {
            cores[i] = smile.torch.Native.gatedDeltaDecodeFused(narrow(mixedRaw, 0, i, 1), st.conv, convWeightF,
                    narrow(a, 0, i, 1), narrow(b, 0, i, 1), aLog, dtBias, st.recurrent, hk, hv, dk, dv);
            if (cores[i] == null) {
                return null;
            }
            smile.torch.Native.copy_(narrow(ckpt[0][0], 0, i, 1), st.conv);
            smile.torch.Native.copy_(narrow(ckpt[1][0], 0, i, 1), st.recurrent);
        }
        Tensor core = r == 1 ? cores[0] : cat(0, cores);                                     // [R * Hv, Dv]
        Tensor gated = smile.torch.Native.q4GdnGatedNorm(core, reshape(z, (long) r * hv, dv), normWeight, args.normEps());
        if (gated == null) {
            return null;
        }
        return linear(reshape(gated, r, valueDim), outProj);
    }

    /** Sets the state to the checkpoint of row {@code row}. */
    void restore(State st, Tensor[][] ckpt, int row) {
        smile.torch.Native.copy_(st.conv, narrow(ckpt[0][0], 0, row, 1));
        smile.torch.Native.copy_(st.recurrent, narrow(ckpt[1][0], 0, row, 1));
    }

    State newState() {
        var bf = new Tensor.Options().dtype(ScalarType.BFloat16).device(device());
        var fl = new Tensor.Options().dtype(ScalarType.Float).device(device());
        return new State(keep(Tensor.zeros(bf, 1, convDim, args.convKernel() - 1)),
                keep(Tensor.zeros(fl, 1, args.linearValueHeads(), args.linearKeyDim(), args.linearValueDim())));
    }

    /**
     * The layer on a chunk of tokens.
     *
     * @param x  the block input {@code [T, dim]} (bfloat16).
     * @param st the request's state (updated).
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor x, State st) {
        long t = x.size(0);
        if (t == 1 && fusedDecode && x.dtype() == ScalarType.BFloat16) {
            Tensor fast = decodeFused(x, st);
            if (fast != null) {
                return fast;
            }
        }
        int hk = args.linearKeyHeads();
        int hv = args.linearValueHeads();
        int dk = args.linearKeyDim();
        int dv = args.linearValueDim();
        Tensor mixedRaw = linear(x, inProjQkv);                                              // [T, convDim]
        Tensor z = reshape(linear(x, inProjZ), t * hv, dv);
        Tensor b = reshape(linear(x, inProjB), 1, t, hv);
        Tensor a = reshape(linear(x, inProjA), 1, t, hv);
        Tensor mixed = contiguous(o("aten::transpose.int", reshape(mixedRaw, 1, t, convDim), 1L, 2L));   // [1, convDim, T]
        Tensor conv = GatedDeltaRule.causalConv1dUpdate(mixed, st.conv, convWeight.to(ScalarType.BFloat16));
        Tensor mc = contiguous(o("aten::transpose.int", conv, 1L, 2L));                       // [1, T, convDim]
        Tensor q = reshape(contiguous(narrow(mc, 2, 0, keyDim)), 1, t, hk, dk);
        Tensor k = reshape(contiguous(narrow(mc, 2, keyDim, keyDim)), 1, t, hk, dk);
        Tensor v = reshape(contiguous(narrow(mc, 2, 2L * keyDim, valueDim)), 1, t, hv, dv);
        int rep = hv / hk;
        if (rep > 1) {
            q = GatedDeltaRule.repeatHeads(q, rep);
            k = GatedDeltaRule.repeatHeads(k, rep);
        }
        Tensor[] gates = GatedDeltaRule.computeBetaAndDecayGate(a, b, aLog, dtBias);
        Tensor core = GatedDeltaRule.recurrentGatedDeltaRule(q, k, v, gates[0], gates[1], st.recurrent, true, true)._1();
        // gated RMS norm; this model gates with sigmoid(z) (config output_gate_type), not silu(z)
        Tensor c = f32(reshape(core, t * hv, dv));
        Tensor var = o("aten::mean.dim", mul(c, c), new long[]{-1}, true);
        Tensor normed = mul(mul(c, o("aten::rsqrt", o("aten::add.Scalar", var, args.normEps()))), normWeight);
        Tensor gated = bf16(mul(normed, sigmoid(f32(z))));
        return linear(reshape(gated, t, valueDim), outProj);
    }
}
