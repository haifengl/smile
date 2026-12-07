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
import smile.torch.Native;
import static smile.llm.model.qwen4.Qx.*;

/**
 * The MoE of a layer: a softmax router (top 8 of 256, renormalised), routed SwiGLU experts in fp8 with 128x128 block scales
 * on the Marlin kernel, and a shared expert with a sigmoid gate.
 */
final class Qwen4Moe {
    private final Qwen4ModelArgs args;
    private final Tensor router;             // [experts, dim] bf16
    private final Tensor sharedGateUp;       // [2 * inter, dim] (gate rows first)
    private final Tensor sharedDown;         // [dim, inter]
    private final Tensor sharedExpertGate;   // [1, dim]
    private Tensor w13q;
    private Tensor w13s;
    private Tensor w2q;
    private Tensor w2s;

    Qwen4Moe(DeepSeekCheckpoint ck, String prefix, Qwen4ModelArgs args) {
        this.args = args;
        this.router = load(ck, prefix + "gate.weight");
        this.sharedGateUp = keep(cat(0, ck.get(prefix + "shared_expert.gate_proj.weight").to(device()),
                ck.get(prefix + "shared_expert.up_proj.weight").to(device())));
        this.sharedDown = load(ck, prefix + "shared_expert.down_proj.weight");
        this.sharedExpertGate = load(ck, prefix + "shared_expert_gate.weight");
        loadExperts(ck, prefix + "experts.");
    }

    /** Repacks the experts of the layer (gate rows first, then up rows) for the Marlin kernel. */
    private void loadExperts(DeepSeekCheckpoint ck, String prefix) {
        int experts = args.numExperts();
        int inter = args.moeInter();
        int dim = args.dim();
        int bs = 128;
        smile.util.AutoScope scope = new smile.util.AutoScope();
        Tensor.push(scope);
        try {
            var f8 = new Tensor.Options().device(device()).dtype(ScalarType.Float8e4m3fn);
            var f32 = new Tensor.Options().device(device()).dtype(ScalarType.Float);
            Tensor s13w = Tensor.empty(f8, experts, 2L * inter, dim);
            Tensor s13s = Tensor.empty(f32, experts, 2L * inter / bs, dim / bs);
            Tensor s2w = Tensor.empty(f8, experts, dim, inter);
            Tensor s2s = Tensor.empty(f32, experts, (long) dim / bs, inter / bs);
            for (int e = 0; e < experts; e++) {
                String p = prefix + e + ".";
                copyInto(s13w, e, 0, ck.get(p + "gate_proj.weight").to(device()));
                copyInto(s13w, e, inter, ck.get(p + "up_proj.weight").to(device()));
                copyInto(s13s, e, 0, ck.get(p + "gate_proj.weight_scale_inv").to(device()));
                copyInto(s13s, e, inter / bs, ck.get(p + "up_proj.weight_scale_inv").to(device()));
                copyInto(s2w, e, 0, ck.get(p + "down_proj.weight").to(device()));
                copyInto(s2s, e, 0, ck.get(p + "down_proj.weight_scale_inv").to(device()));
            }
            this.w13q = keep(Native.marlinFp8RepackWeightStack(s13w));
            this.w13s = keep(Native.marlinFp8RepackBlockScalesStack(s13s));
            this.w2q = keep(Native.marlinFp8RepackWeightStack(s2w));
            this.w2s = keep(Native.marlinFp8RepackBlockScalesStack(s2s));
        } finally {
            Tensor.pop();
        }
    }

    private static void copyInto(Tensor dst, int expert, long rowOffset, Tensor src) {
        Tensor slot = narrow(o("aten::select.int", dst, 0L, (long) expert), 0, rowOffset, src.size(0));
        Native.copy_(slot, src);
    }

    /** {@code SMILE_QWEN4_HOST_ALIGN=1} lays the experts out on the host, in index order (a determinism experiment). */
    static final boolean HOST_ALIGN = System.getenv("SMILE_QWEN4_HOST_ALIGN") != null;

    /** The layout {@code smile_moe_align_block_size} makes, with the rows of every expert in index order. */
    private Tensor hostAlign(Tensor ids, int block) {
        long[] id = o("aten::contiguous", ids).to(smile.deep.tensor.Device.CPU()).longArray();
        int experts = args.numExperts();
        int numel = id.length;
        int[] count = new int[experts];
        for (long e : id) {
            count[(int) e]++;
        }
        int padded = (numel + experts * (block - 1) + block - 1) / block * block;
        int blocks = padded / block;
        int[] out = new int[padded + blocks + 1];
        java.util.Arrays.fill(out, 0, padded, numel);
        java.util.Arrays.fill(out, padded, padded + blocks, -1);
        int[] start = new int[experts];
        int off = 0;
        for (int e = 0; e < experts; e++) {
            start[e] = off;
            int pad = (count[e] + block - 1) / block * block;
            for (int b = 0; b < pad / block; b++) {
                out[padded + off / block + b] = e;
            }
            off += pad;
        }
        out[padded + blocks] = off;
        int[] cursor = new int[experts];
        for (int i = 0; i < numel; i++) {
            int e = (int) id[i];
            out[start[e] + cursor[e]++] = i;
        }
        return Tensor.of(out).to(device());
    }

    private int moeBlockSize(long tokens) {
        int block = 8;
        for (int candidate : new int[]{8, 16, 32, 48, 64}) {
            block = candidate;
            if ((double) tokens * args.topk() / args.numExperts() / candidate < 0.9) {
                break;
            }
        }
        return block;
    }

    /**
     * The MoE output.
     *
     * @param x the block input {@code [T, dim]} (bfloat16).
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor x) {
        long n = x.size(0);
        int topk = args.topk();
        int dim = args.dim();
        Tensor logits = f32(linear(x, router));                                  // [T, experts]
        Tensor probs = o("aten::softmax.int", logits, 1L, null);
        Tensor[] tk = many("aten::topk", probs, (long) topk, 1L, true, true);
        Tensor weights = o("aten::div.Tensor", tk[0], o("aten::sum.dim_IntList", tk[0], new long[]{1}, true));
        Tensor ids = contiguous(tk[1]);

        Tensor flat = contiguous(bf16(x));
        int block = moeBlockSize(n);
        Tensor align = HOST_ALIGN ? hostAlign(ids, block) : Native.moeAlignBlockSize(ids, 0, args.numExperts(), block);
        Tensor gateUp = Native.marlinMoeFp8Gemm(flat, w13q, w13s, align, contiguous(weights), block, topk, false);
        Tensor act = Native.glmSwiglu(gateUp, 0.0);
        if (act == null) {
            Tensor gate = f32(narrow(gateUp, 1, 0, args.moeInter()));
            Tensor up = f32(narrow(gateUp, 1, args.moeInter(), args.moeInter()));
            act = contiguous(mul(silu(gate), up).to(ScalarType.BFloat16));
        }
        Tensor down = Native.marlinMoeFp8Gemm(act, w2q, w2s, align, contiguous(weights), block, 1, true);
        Tensor routed = o("aten::sum.dim_IntList", reshape(f32(down), n, topk, dim), new long[]{1}, false);   // [T, dim] float32

        Tensor sGateUp = linear(x, sharedGateUp);                                // [T, 2 * inter]
        Tensor sAct = Native.glmSwiglu(sGateUp, 0.0);
        if (sAct == null) {
            long si = sharedGateUp.size(0) / 2;
            sAct = mul(silu(contiguous(narrow(sGateUp, 1, 0, si))), contiguous(narrow(sGateUp, 1, si, si)));
        }
        Tensor shared = linear(sAct, sharedDown);                                // [T, dim] bf16
        Tensor factor = sigmoid(linear(x, sharedExpertGate));                    // [T, 1]
        return bf16(add(routed, f32(mul(shared, factor))));
    }
}
