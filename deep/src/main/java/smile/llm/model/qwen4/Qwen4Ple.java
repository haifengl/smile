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
import static smile.llm.model.qwen4.Qx.*;

/**
 * The n-gram embedding layer (PLE): hashes of the last 2 and 3 tokens pick rows of a 160M-row fp8 table that lives in host
 * memory; the rows gate a value, and a dilated causal convolution adds a short-range term to the residual stream.
 */
final class Qwen4Ple {
    private final Qwen4ModelArgs args;
    private final long[] multipliers;
    private final long[] sizes;
    private final long[] offsets;
    private final int shardRows;
    private final Tensor table;            // [rows, 128] uint8 (e4m3 bytes) in host memory
    private final Tensor tableScale;       // bf16 [1]
    private final Tensor keyProj;          // [hc*dim, pleDim]
    private final Tensor valueProj;        // [dim, pleDim]
    private final Tensor normKey;
    private final Tensor normQuery;
    private final Tensor normConv;
    private final Tensor convWeight;       // [hc*dim, 4]

    /** Per-request state: the last tokens and the last inputs of the convolution. */
    static final class State {
        final long[] previous;
        Tensor conv;                       // [stateLen, hc*dim] bfloat16

        State(int ngram, long eos, Tensor conv) {
            this.previous = new long[ngram - 1];
            java.util.Arrays.fill(previous, eos);
            this.conv = conv;
        }

        void close() {
            conv.close();
        }
    }

    Qwen4Ple(DeepSeekCheckpoint ck, Qwen4ModelArgs args) {
        this.args = args;
        String p = args.layerPrefix(args.pleLayer()) + "ple.";
        String e = p + "ple_embedding.";
        this.multipliers = ck.get(e + "layer_multipliers").longArray();
        this.sizes = ck.get(e + "ngram_heads_vocab_sizes").longArray();
        this.offsets = ck.get(e + "ngram_heads_offsets").longArray();
        this.tableScale = keep(ck.get(e + "ngram_embedding.weight_scale").to(device()));
        int shards = 0;
        while (ck.has(e + "ngram_embedding.shard_" + shards + ".weight")) {
            shards++;
        }
        Tensor first = ck.get(e + "ngram_embedding.shard_0.weight");
        this.shardRows = (int) first.size(0);
        long width = first.size(1);
        var opts = new Tensor.Options().dtype(ScalarType.UInt8).device(smile.deep.tensor.Device.CPU());
        this.table = keep(Tensor.empty(opts, (long) shards * shardRows, width));
        for (int i = 0; i < shards; i++) {
            Tensor shard = ck.get(e + "ngram_embedding.shard_" + i + ".weight");
            smile.torch.Native.copy_(narrow(table, 0, (long) i * shardRows, shard.size(0)), o("aten::view.dtype", shard, ScalarType.UInt8));
        }
        this.keyProj = load(ck, p + "key_proj.weight");
        this.valueProj = load(ck, p + "value_proj.weight");
        this.normKey = gemmaWeight(ck, p + "norm_key.weight");
        this.normQuery = gemmaWeight(ck, p + "norm_query.weight");
        this.normConv = gemmaWeight(ck, p + "norm_conv.weight");
        this.convWeight = keep(reshape(ck.get(p + "conv1d.weight").to(device()), (long) args.hcCount() * args.dim(), args.pleConvKernel()));
    }

    /** The convolution state after the first {@code rows} rows of a window saved by {@link #apply(Tensor, Tensor, long, State, Tensor)}. */
    void restore(State st, Tensor window, int rows) {
        long state = (long) (args.pleConvKernel() - 1) * args.ngramSize();
        smile.torch.Native.copy_(st.conv, narrow(window, 0, rows, state));
    }

    /** The rows of the window buffer: {@code stateLen + window}. */
    Tensor newWindow(int rows) {
        long state = (long) (args.pleConvKernel() - 1) * args.ngramSize();
        return keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.BFloat16).device(device()), state + rows, (long) args.hcCount() * args.dim()));
    }

    State newState() {
        long state = (long) (args.pleConvKernel() - 1) * args.ngramSize();
        return new State(args.ngramSize(), args.eosTokenId(),
                keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.BFloat16).device(device()), state, (long) args.hcCount() * args.dim())));
    }

    /** The hash ids {@code [T, heads]} of the tokens of a chunk (and the new previous tokens in {@code st}). */
    long[] ngramIds(int[] ids, State st) {
        int heads = args.headsPerNgram() * (args.ngramSize() - 1);
        long[] out = new long[ids.length * heads];
        long eos = args.eosTokenId();
        long[] cand = new long[args.ngramSize() - 1];
        for (int t = 0; t < ids.length; t++) {
            boolean crossed = false;
            for (int s = 1; s <= cand.length; s++) {
                long c = t - s >= 0 ? ids[t - s] : st.previous[st.previous.length - (s - t)];
                if (crossed) {
                    c = eos;
                }
                crossed |= c == eos;
                cand[s - 1] = c;
            }
            for (int g = 0; g < heads; g++) {
                int order = g / args.headsPerNgram() + 2;
                long mixed = (long) ids[t] * multipliers[0];
                for (int s = 1; s <= cand.length; s++) {
                    if (order > s) {
                        mixed ^= cand[s - 1] * multipliers[s];
                    }
                }
                out[t * heads + g] = Math.floorMod(mixed, sizes[g]) + offsets[g];
            }
        }
        int keep = st.previous.length;
        long[] next = new long[keep];
        for (int i = 0; i < keep; i++) {
            int src = ids.length - keep + i;
            next[i] = src >= 0 ? ids[src] : st.previous[st.previous.length + src];
        }
        System.arraycopy(next, 0, st.previous, 0, keep);
        return out;
    }

    /**
     * The layer.
     *
     * @param x   the stream {@code [T, hc*dim]} (bfloat16).
     * @param ids the tokens of the chunk.
     * @param st  the request state (updated).
     * @return the new stream.
     */
    Tensor forward(Tensor x, int[] ids, State st) {
        long t = ids.length;
        return apply(x, rows(ids, st), t, st);
    }

    /** The table rows {@code [T * heads, 128]} (uint8, on the device) of the tokens; updates the previous tokens in {@code st}. */
    Tensor rows(int[] ids, State st) {
        long[] hashed = ngramIds(ids, st);
        return keepRows(o("aten::index_select", table, 0L, Tensor.of(hashed)).to(device()));
    }

    private static Tensor keepRows(Tensor t) {
        return t;
    }

    /** The layer from the table rows (all device operators, fixed shapes for one token). */
    Tensor apply(Tensor x, Tensor rowsU8, long t, State st) {
        return apply(x, rowsU8, t, st, null);
    }

    /**
     * The layer from the table rows; {@code window} (when not {@code null}, {@code [stateLen + T, hc*dim]}) receives the
     * inputs of the convolution so that the state after any prefix of the chunk can be restored.
     */
    Tensor apply(Tensor x, Tensor rowsU8, long t, State st, Tensor window) {
        int hc = args.hcCount();
        int dim = args.dim();
        Tensor emb = mul(o("aten::view.dtype", rowsU8, ScalarType.Float8e4m3fn).to(ScalarType.BFloat16), tableScale);
        emb = reshape(emb, t, args.pleDim());
        Tensor key = linear(emb, keyProj);                                                         // [T, hc*dim]
        Tensor value = linear(emb, valueProj);                                                     // [T, dim]
        Tensor kn = gemmaRms(key, normKey, args.normEps(), dim);
        Tensor qn = gemmaRms(x, normQuery, args.normEps(), dim);
        Tensor prod = reshape(mul(kn, qn), t, hc, dim);
        Tensor dot = o("aten::sum.dim_IntList", prod, new long[]{-1}, true);                      // [T, hc, 1] bf16
        Tensor d = o("aten::div.Scalar", dot, Math.sqrt(dim));
        Tensor sign = o("aten::sign", d);
        Tensor mag = o("aten::sqrt", o("aten::clamp", o("aten::abs", d), 1e-6, null));
        Tensor g = sigmoid(mul(sign, mag));                                                        // [T, hc, 1]
        Tensor gated = reshape(mul(g, reshape(value, t, 1, dim)), t, (long) hc * dim);             // [T, hc*dim]
        Tensor normed = gemmaRms(gated, normConv, args.normEps(), dim);
        // causal dilated depthwise convolution: out[t] = silu(sum_k w[k] * input[t + k*dilation - state])
        int dilation = args.ngramSize();
        int stateLen = (args.pleConvKernel() - 1) * dilation;
        Tensor cat = cat(0, st.conv, normed);                                                      // [state + T, C]
        Tensor acc = null;
        for (int k = 0; k < args.pleConvKernel(); k++) {
            Tensor tap = mul(f32(narrow(cat, 0, (long) k * dilation, t)), o("aten::select.int", f32(convWeight), 1L, (long) k));
            acc = acc == null ? tap : add(acc, tap);
        }
        Tensor conv = silu(bf16(acc));
        if (window != null) {
            smile.torch.Native.copy_(window, cat);
        }
        smile.torch.Native.copy_(st.conv, narrow(cat, 0, cat.size(0) - stateLen, stateLen));      // in place: a fixed address for CUDA graphs
        return add(x, bf16(add(f32(gated), f32(conv))));
    }
}
