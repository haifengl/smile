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
 * Mistral 5 linear attention ("GDP"): a delta-rule recurrent state per head with several Householder updates per
 * token, gated by a per-head decay, with a short depthwise convolution in front.
 *
 * <p>A call takes either new positions of one sequence, or one new position of each of several sequences. A token's Householder updates are that many steps of the gated delta rule, the decay
 * applied by the first only and the output read after the last, so on a GPU the recurrence runs on the fused kernel
 * of the Gated DeltaNet models. The reference path ({@code SMILE_MISTRAL_REFERENCE_GDP=1}, or no kernel) takes one
 * Java step per token.
 *
 * @author Haifeng Li
 */
final class Mistral5Gdp {
    /** The recurrent state of one sequence in one layer. */
    static final class State implements AutoCloseable {
        /** {@code [kernel - 1, qkv]} float32: the last inputs of the convolution. */
        private Tensor tail;
        /** {@code [1, heads, key, value]} float32, the layout of the recurrent kernel. */
        private Tensor memory;
        private Tensor savedTail, savedMemory;

        /** Makes the state that of an empty sequence, keeping the buffers where they are. */
        void reset() {
            if (tail != null) {
                o("aten::zero_", tail).close();
                o("aten::zero_", memory).close();
            }
        }

        /** Remembers the state, so that a rehearsal of a step can be undone with {@link #restore}. */
        void save() {
            savedTail = keep(o("aten::clone", tail));
            savedMemory = keep(o("aten::clone", memory));
        }

        void restore() {
            Native.copy_(tail, savedTail);
            Native.copy_(memory, savedMemory);
            savedTail.close();
            savedMemory.close();
            savedTail = null;
            savedMemory = null;
        }

        @Override
        public void close() {
            if (tail != null) {
                tail.close();
                memory.close();
                tail = null;
                memory = null;
            }
        }
    }

    private static final boolean REFERENCE = "1".equals(System.getenv("SMILE_MISTRAL_REFERENCE_GDP"));

    private final Mistral5ModelArgs args;
    private final Tensor wq, wk, wv, wz, wo, wd, wb;
    private final Tensor conv;    // [qkv, kernel] float32
    private final Tensor aLog, dtBias, oNorm;

    private final Mistral5Parallel par;

    Mistral5Gdp(DeepSeekCheckpoint ck, String prefix, Mistral5ModelArgs args, Device device, Mistral5Parallel par) {
        this.args = args;
        this.par = par;
        String p = prefix + ".attention.";
        wq = par.shard(ck, p + "wq.weight", 0, device);
        wk = par.shard(ck, p + "wk.weight", 0, device);
        wv = par.shard(ck, p + "wv.weight", 0, device);
        wz = par.shard(ck, p + "wo_gate.weight", 0, device);
        wo = par.shard(ck, p + "wo.weight", 1, device);
        wd = par.shard(ck, p + "w_decay.weight", 0, device);
        wb = par.shard(ck, p + "w_beta.weight", 0, device);
        conv = scoped(() -> f32(cat(0, par.chunk(ck.get(p + "q_conv1d.weight"), 0, device),
                par.chunk(ck.get(p + "k_conv1d.weight"), 0, device), par.chunk(ck.get(p + "v_conv1d.weight"), 0, device))));
        aLog = scoped(() -> f32(par.chunk(ck.get(p + "decay.A_log"), 0, device)));
        dtBias = scoped(() -> f32(par.chunk(ck.get(p + "decay.dt_bias"), 0, device)));
        oNorm = par.shard(ck, p + "o_norm.weight", 0, device);
    }

    /** Whether {@link #forward} runs without host loops. */
    boolean capturable() {
        return !REFERENCE && conv.device().isCUDA();
    }

    /**
     * Runs the layer over new positions: several of one sequence, or one of each of several sequences.
     *
     * @param x      {@code [T, dim]} bfloat16.
     * @param states the states of the sequences, updated; one, or {@code T} of them.
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor x, State[] states) {
        long t = x.size(0);
        int batch = states.length;
        long steps = t / batch;
        int heads = par.share(args.gdpKeyHeads());
        int keyDim = args.gdpKeyDim();
        int valueDim = args.gdpValueDim();
        int updates = args.gdpHouseholders();
        int kernel = args.gdpConvKernel();
        if (batch > 1 && steps != 1) {
            throw new IllegalArgumentException("a batch of sequences takes one position each");
        }

        Tensor qkv = f32(cat(-1, linear(x, wq), linear(x, wk), linear(x, wv)));
        // the states are updated in place: a captured decode graph keeps the buffers' addresses
        for (State state : states) {
            if (state.tail == null) {
                state.tail = keep(zeros(x.device(), kernel - 1, qkv.size(1)));
                state.memory = keep(zeros(x.device(), 1, heads, keyDim, valueDim));
            }
        }
        Tensor y;
        Tensor memory;
        if (batch == 1) {
            State state = states[0];
            Tensor extended = cat(0, state.tail, qkv);
            y = mul(narrow(extended, 0, 0, t), select(conv, 1, 0).unsqueeze(0));
            for (int i = 1; i < kernel; i++) {
                y = add(y, mul(narrow(extended, 0, i, t), select(conv, 1, i).unsqueeze(0)));
            }
            Native.copy_(state.tail, narrow(extended, 0, extended.size(0) - (kernel - 1), kernel - 1));
            memory = state.memory;
        } else {
            Tensor[] tails = new Tensor[batch];
            Tensor[] memories = new Tensor[batch];
            for (int b = 0; b < batch; b++) {
                tails[b] = states[b].tail;
                memories[b] = states[b].memory;
            }
            Tensor extended = cat(1, stack(0, tails), unsqueeze(qkv, 1));     // [batch, kernel, qkv]
            y = mul(select(extended, 1, 0), select(conv, 1, 0).unsqueeze(0));
            for (int i = 1; i < kernel; i++) {
                y = add(y, mul(select(extended, 1, i), select(conv, 1, i).unsqueeze(0)));
            }
            for (int b = 0; b < batch; b++) {
                Native.copy_(states[b].tail, narrow(select(extended, 0, b), 0, 1, kernel - 1));
            }
            memory = cat(0, memories);
        }
        y = f32(bf16(silu(y)));

        long qWidth = (long) heads * keyDim;
        long kWidth = qWidth * updates;
        Tensor q = reshape(narrow(y, 1, 0, qWidth), t, heads, keyDim);
        Tensor k = reshape(narrow(y, 1, qWidth, kWidth), t, heads, updates, keyDim);
        Tensor v = reshape(narrow(y, 1, qWidth + kWidth, y.size(1) - qWidth - kWidth), t, heads, updates, valueDim);

        Tensor d = add(f32(linear(x, wd)), dtBias);
        Tensor softplus = o("aten::where.self", o("aten::le.Scalar", d, 20.0), o("aten::log1p", o("aten::exp", d)), d);
        // the logarithm of the decay
        Tensor rate = o("aten::clamp_min", mul(mul(o("aten::exp", aLog), softplus), -1.0), args.gdpDecayLowerBound());
        Tensor beta = reshape(sigmoid(f32(linear(x, wb))), t, heads, updates);

        q = mul(q, l2Inverse(q));
        k = mul(k, l2Inverse(k));

        Tensor o = REFERENCE || !x.device().isCUDA() ? null : kernel(q, k, v, rate, beta, memory, batch);
        if (o == null) {
            Tensor scaled = mul(q, 1.0 / Math.sqrt(keyDim));
            Tensor decay = o("aten::exp", rate);
            Tensor[] rows = new Tensor[batch];
            for (int b = 0; b < batch; b++) {
                rows[b] = loop(narrow(scaled, 0, b * steps, steps), narrow(k, 0, b * steps, steps),
                        narrow(v, 0, b * steps, steps), narrow(decay, 0, b * steps, steps),
                        narrow(beta, 0, b * steps, steps), narrow(memory, 0, b, 1));
            }
            o = cat(0, rows);
        }
        if (batch > 1) {
            for (int b = 0; b < batch; b++) {
                Native.copy_(states[b].memory, narrow(memory, 0, b, 1));
            }
        }
        o = bf16(o);
        Tensor z = reshape(linear(x, wz), t, heads, valueDim);
        o = mul(o, bf16(silu(f32(z))));
        o = rms(o, reshape(oNorm, heads, valueDim), args.normEps());

        return par.columnLinear(reshape(o, t, (long) heads * valueDim), wo);
    }

    /**
     * The recurrence on the fused kernel, updating {@code memory} in place; {@code null} if there is no kernel.
     * The {@code T} rows are {@code batch} sequences of equal length. Returns {@code [T, heads, value]} float32.
     */
    private Tensor kernel(Tensor q, Tensor k, Tensor v, Tensor rate, Tensor beta, Tensor memory, int batch) {
        long t = q.size(0);
        long heads = q.size(1);
        long updates = k.size(2);
        long steps = t / batch * updates;
        // one kernel step per update: [batch, steps, heads, ..]; the kernel scales q by 1 / sqrt(key)
        Tensor qs = o("aten::repeat_interleave.self_int", q, updates, 0L);
        Tensor ks = o("aten::contiguous", k.permute(0, 2, 1, 3));
        Tensor vs = o("aten::contiguous", v.permute(0, 2, 1, 3));
        Tensor[] rates = new Tensor[(int) updates];
        rates[0] = rate;
        for (int j = 1; j < updates; j++) {
            rates[j] = o("aten::zeros_like", rate);
        }
        Tensor g = o("aten::contiguous", stack(1, rates));
        Tensor b = o("aten::contiguous", beta.permute(0, 2, 1));
        Tensor out = Native.recurrentGatedDeltaRule(
                reshape(qs, batch, steps, heads, q.size(2)), reshape(ks, batch, steps, heads, k.size(3)),
                reshape(vs, batch, steps, heads, v.size(3)), reshape(g, batch, steps, heads),
                reshape(b, batch, steps, heads),
                memory, false);
        return out == null ? null : select(reshape(out, t, updates, heads, v.size(3)), 1, updates - 1);
    }

    /** The reference recurrence, one Java step per token; {@code memory} is updated in place. */
    private static Tensor loop(Tensor q, Tensor k, Tensor v, Tensor decay, Tensor beta, Tensor memory) {
        long t = q.size(0);
        long heads = q.size(1);
        long updates = k.size(2);
        Tensor current = o("aten::clone", memory.permute(0, 1, 3, 2)).squeeze(0);        // [heads, value, key]
        Tensor[] outputs = new Tensor[(int) t];
        for (int i = 0; i < t; i++) {
            long step = i;
            Tensor before = current;
            Tensor[] r = scopedAll(() -> {
                Tensor s = mul(before, reshape(select(decay, 0, step), heads, 1, 1));
                for (int j = 0; j < updates; j++) {
                    Tensor kj = select(select(k, 0, step), 1, j);             // [heads, key]
                    Tensor vj = select(select(v, 0, step), 1, j);             // [heads, value]
                    Tensor b = unsqueeze(select(select(beta, 0, step), 1, j), 1);
                    Tensor delta = mul(b, sub(vj, einsum("hvk,hk->hv", s, kj)));
                    s = add(s, mul(unsqueeze(delta, 2), unsqueeze(kj, 1)));
                }
                return new Tensor[]{s, einsum("hvk,hk->hv", s, select(q, 0, step))};
            });
            current.close();
            current = r[0];
            outputs[i] = r[1];
        }
        Native.copy_(memory, o("aten::contiguous", unsqueeze(current.permute(0, 2, 1), 0)));
        return stack(0, outputs);
    }

    private static Tensor l2Inverse(Tensor x) {
        Tensor ss = o("aten::sum.dim_IntList", mul(x, x), new long[]{-1}, true);
        return o("aten::rsqrt", add(ss, 1e-6));
    }
}
