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
import smile.torch.Aten;

import static smile.llm.model.mistral.Mx.*;

/**
 * Mistral 5 mixture of experts: a shared expert, and routed experts working in a narrower latent space whose
 * weights are stored as MXFP4 (E2M1 pairs with one power-of-two scale per 32 inputs).
 *
 * <p>On a GPU the routed experts run on the Marlin MoE kernel ({@link Mistral5MarlinExperts}). The reference path
 * ({@code SMILE_MISTRAL_REFERENCE_MOE=1}, or no kernel) dequantizes every expert when a row selects it. With several ranks each owns a contiguous
 * block of the routed experts and a chunk of the shared expert's rows.
 *
 * @author Haifeng Li
 */
final class Mistral5Moe {
    private static final float[] E2M1 = {0, 0.5f, 1, 1.5f, 2, 3, 4, 6, -0f, -0.5f, -1, -1.5f, -2, -3, -4, -6};

    private static final boolean REFERENCE = "1".equals(System.getenv("SMILE_MISTRAL_REFERENCE_MOE"));

    private final Mistral5ModelArgs args;
    private final Mistral5MarlinExperts marlin;
    private final Tensor gate, bias, down, up, norm, shared1, shared2, lut;
    private final Tensor[] w1, s1, w2, s2;

    private final Mistral5Parallel par;

    Mistral5Moe(DeepSeekCheckpoint ck, String prefix, Mistral5ModelArgs args, Device device, Mistral5Parallel par) {
        this.args = args;
        this.par = par;
        String p = prefix + ".";
        gate = scoped(() -> f32(load(ck, p + "gate.weight", device)));
        bias = scoped(() -> f32(load(ck, p + "router_biases", device)));
        down = weight(ck, p + "routed_expert_down_proj.weight", device);
        up = weight(ck, p + "routed_expert_up_proj.weight", device);
        norm = weight(ck, p + "routed_expert_norm.weight", device);
        shared1 = par.shard(ck, p + "shared_experts.w1.weight", 0, device);
        shared2 = par.shard(ck, p + "shared_experts.w2.weight", 1, device);
        lut = scoped(() -> Tensor.of(E2M1, E2M1.length).to(device));
        int n = args.experts();
        w1 = new Tensor[n];
        s1 = new Tensor[n];
        w2 = new Tensor[n];
        s2 = new Tensor[n];
        boolean kernel = !REFERENCE && device.isCUDA() && smile.torch.Native.marlinMoeNvfp4Available();
        marlin = kernel ? new Mistral5MarlinExperts(ck, p + "experts", args, device, par) : null;
        for (int e = par.rank() * par.share(n); !kernel && e < (par.rank() + 1) * par.share(n); e++) {
            String x = p + "experts." + e + ".";
            w1[e] = weight(ck, x + "w1.weight", device);
            s1[e] = weight(ck, x + "w1.weight_scale", device);
            w2[e] = weight(ck, x + "w2.weight", device);
            s2[e] = weight(ck, x + "w2.weight_scale", device);
        }
    }

    /** MXFP4 {@code [N, K/2]} with E8M0 scales {@code [N, K/32]} to bfloat16 {@code [N, K]}. */
    private Tensor dequantize(Tensor w, Tensor scale) {
        Tensor raw = w.to(ScalarType.Int32);
        Tensor low = o("aten::bitwise_and.Scalar", raw, 15L);
        Tensor high = o("aten::div.Scalar_mode", raw, 16L, "floor").to(ScalarType.Int32);
        Tensor pairs = reshape(stack(-1, low, high), -1);
        Tensor values = reshape(o("aten::index_select", lut, 0L, pairs), scale.size(0), scale.size(1), 32);
        // an E8M0 byte is the exponent field of a float32
        Tensor bits = o("aten::mul.Scalar", scale.to(ScalarType.Int32), 1L << 23).to(ScalarType.Int32);
        Tensor s = o("aten::view.dtype", bits, ScalarType.Float);
        return bf16(reshape(mul(values, unsqueeze(s, -1)), scale.size(0), -1));
    }

    /** Whether {@link #routed} runs without host reads. */
    boolean capturable() {
        return marlin != null;
    }

    /** The shared expert on {@code [T, dim]} bfloat16. */
    Tensor shared(Tensor x) {
        return par.columnLinear(activation(linear(x, shared1), args.activationClamp()), shared2);
    }

    /** The routed experts on {@code [T, dim]} bfloat16. */
    Tensor routed(Tensor x) {
        int t = (int) x.size(0);
        int per = args.expertsPerToken();
        Tensor logits = linear(f32(x), gate);
        Tensor ids = Aten.call("aten::topk", add(logits, bias), (long) per, -1L, true, true)[1];
        Tensor weights = sigmoid(o("aten::gather", logits, 1L, ids));
        Tensor total = o("aten::sum.dim_IntList", weights, new long[]{-1}, true);
        Tensor flat = reshape(mul(o("aten::div.Tensor", weights, total), args.routedScale()), -1);

        Tensor latent = linear(x, down);
        if (marlin != null) {
            Tensor sum = marlin.forward(latent, ids, o("aten::contiguous", reshape(flat, t, per)));
            return linear(rms(par.sum(sum), norm, args.normEps()), up);
        }
        Tensor out = zeros(x.device(), t, latent.size(1));
        long[] chosen = o("aten::contiguous", ids).to(Device.CPU()).longArray();
        var byExpert = new java.util.TreeMap<Integer, java.util.List<int[]>>();
        for (int i = 0; i < chosen.length; i++) {
            byExpert.computeIfAbsent((int) chosen[i], e -> new java.util.ArrayList<>()).add(new int[]{i / per, i});
        }
        for (var entry : byExpert.entrySet()) {
            int e = entry.getKey();
            if (w1[e] == null) {
                continue;       // another rank's expert
            }
            var hits = entry.getValue();
            long[] rows = hits.stream().mapToLong(h -> h[0]).toArray();
            long[] slots = hits.stream().mapToLong(h -> h[1]).toArray();
            scopedAll(() -> {
                Tensor index = Tensor.of(rows, rows.length).to(x.device());
                Tensor slot = Tensor.of(slots, slots.length).to(x.device());
                Tensor h = o("aten::index_select", latent, 0L, index);
                h = activation(linear(h, dequantize(w1[e], s1[e])), args.activationClamp());
                Tensor y = f32(linear(h, dequantize(w2[e], s2[e])));
                Tensor scale = unsqueeze(o("aten::index_select", flat, 0L, slot), 1);
                o("aten::index_add_", out, 0L, index, mul(y, scale));
                return new Tensor[0];
            });
        }
        return linear(rms(par.sum(out), norm, args.normEps()), up);
    }
}
