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
 * The full attention layer with Qwen Sparse Attention: a gated GQA attention whose keys are chosen per query by an indexer
 * (4 heads of 128 dims scoring mean-pooled groups of 4 raw keys, top 512 groups), plus the tokens of the open group.
 */
final class Qwen4Attention {
    private static final int ROWS = Integer.getInteger("smile.qwen4.attention.rows", 256);

    private final Qwen4ModelArgs args;
    private final Tensor qProj;           // [heads * 2 * hd, dim]
    private final Tensor kProj;
    private final Tensor vProj;
    private final Tensor oProj;
    private final Tensor qNorm;           // 1 + w, float
    private final Tensor kNorm;
    private final Tensor indexProj;       // [(heads + 1) * 128, dim]
    private final Tensor indexQNorm;
    private final Tensor indexKNorm;
    private Tensor invFreq;

    /** The caches of one request. */
    static final class State {
        Tensor k;                         // [kvHeads, cap, hd] (a gather over positions needs no transpose)
        Tensor v;
        Tensor raw;                       // [cap, indexHeadDim] raw indexer keys
        Tensor compressed;                // [cap / ratio + 1, indexHeadDim]; the last row is scratch
        int capBlocks;
        int capacity;
        // constants of the fixed-shape decode step (created once: no host transfers inside a CUDA graph)
        Tensor blockIds;                  // int64 [capBlocks]
        Tensor tokenOffsets;              // int64 [ratio]
        Tensor tailOffsets;               // int64 [ratio - 1]
        Tensor lastFour;                  // int64 [ratio] = -(ratio-1) .. 0
        Tensor scratchSlot;               // int64 [1]

        State(Tensor k, Tensor v, Tensor raw, Tensor compressed, int capBlocks, int capacity) {
            this.k = k;
            this.v = v;
            this.raw = raw;
            this.compressed = compressed;
            this.capBlocks = capBlocks;
            this.capacity = capacity;
        }

        void close() {
            k.close();
            v.close();
            raw.close();
            compressed.close();
            for (Tensor t : new Tensor[]{blockIds, tokenOffsets, tailOffsets, lastFour, scratchSlot}) {
                if (t != null) {
                    t.close();
                }
            }
        }
    }

    Qwen4Attention(DeepSeekCheckpoint ck, String prefix, Qwen4ModelArgs args) {
        this.args = args;
        String p = prefix + "self_attn.";
        this.qProj = load(ck, p + "q_proj.weight");
        this.kProj = load(ck, p + "k_proj.weight");
        this.vProj = load(ck, p + "v_proj.weight");
        this.oProj = load(ck, p + "o_proj.weight");
        this.qNorm = gemmaWeight(ck, p + "q_norm.weight");
        this.kNorm = gemmaWeight(ck, p + "k_norm.weight");
        this.indexProj = load(ck, p + "indexer.index_qk_proj.weight");
        this.indexQNorm = gemmaWeight(ck, p + "indexer.q_layernorm.weight");
        this.indexKNorm = gemmaWeight(ck, p + "indexer.k_layernorm.weight");
    }

    State newState(int capacity) {
        var bf = new Tensor.Options().dtype(ScalarType.BFloat16).device(device());
        return new State(
                keep(Tensor.zeros(bf, args.numKvHeads(), capacity, args.headDim())),
                keep(Tensor.zeros(bf, args.numKvHeads(), capacity, args.headDim())),
                keep(Tensor.zeros(bf, capacity, args.indexHeadDim())),
                keep(Tensor.zeros(bf, capacity / args.indexRatio() + 1, args.indexHeadDim())),
                capacity / args.indexRatio(), capacity);
    }

    /** Grows the caches of a request to hold {@code capacity} positions (the addresses change). */
    void grow(State st, int capacity) {
        State bigger = newState(capacity);
        Native.copy_(narrow(bigger.k, 1, 0, st.capacity), st.k);
        Native.copy_(narrow(bigger.v, 1, 0, st.capacity), st.v);
        put(bigger.raw, 0, st.raw);
        put(bigger.compressed, 0, narrow(st.compressed, 0, 0, st.capBlocks));
        st.close();
        st.k = bigger.k;
        st.v = bigger.v;
        st.raw = bigger.raw;
        st.compressed = bigger.compressed;
        st.capBlocks = bigger.capBlocks;
        st.capacity = capacity;
        st.blockIds = null;
        st.tokenOffsets = null;
        st.tailOffsets = null;
        st.lastFour = null;
        st.scratchSlot = null;
    }

    /** Frequency {@code i} reads the {@code i % 3}-th position axis (time, height, width: the interleaved layout, sections 11 / 11 / 10). */
    private Tensor axisIndex;

    /** {@code [n, half]} cos and sin (float32) of three position axes {@code [3, n]}. */
    private Tensor[] cosSin3(Tensor pos3) {
        int half = args.ropeDim() / 2;
        if (axisIndex == null) {
            long[] a = new long[half];
            for (int i = 0; i < half; i++) {
                a[i] = i % 3;
            }
            axisIndex = keep(Tensor.of(a).to(device()));
            cosSin(rangeF(0, 1));       // creates invFreq
        }
        Tensor per = o("aten::transpose.int", o("aten::index_select", pos3, 0L, axisIndex), 0L, 1L);   // [n, half]
        Tensor ang = mul(per, unsqueeze(invFreq, 0));
        return new Tensor[]{o("aten::cos", ang), o("aten::sin", ang)};
    }

    private static Tensor positions3(float[][] rope, long start, long n) {
        float[] flat = new float[(int) (3 * n)];
        for (int a = 0; a < 3; a++) {
            System.arraycopy(rope[a], (int) start, flat, (int) (a * n), (int) n);
        }
        return Tensor.of(flat, 3, n).to(device());
    }

    /** {@code [n, half]} cos and sin (float32) of the positions. */
    private Tensor[] cosSin(Tensor positions) {
        int half = args.ropeDim() / 2;
        if (invFreq == null) {
            float[] f = new float[half];
            for (int i = 0; i < half; i++) {
                f[i] = (float) Math.pow(args.ropeTheta(), -2.0 * i / args.ropeDim());
            }
            invFreq = keep(Tensor.of(f).to(device()));
        }
        Tensor ang = mul(unsqueeze(positions, 1), unsqueeze(invFreq, 0));
        return new Tensor[]{o("aten::cos", ang), o("aten::sin", ang)};
    }

    /** Neox-style rotary embedding of the first {@code ropeDim} dimensions of {@code x [n, heads, d]}. */
    private Tensor rope(Tensor x, Tensor[] cs) {
        int rd = args.ropeDim();
        long d = x.size(2);
        Tensor xf = f32(x);
        Tensor x1 = narrow(xf, 2, 0, rd / 2);
        Tensor x2 = narrow(xf, 2, rd / 2, rd / 2);
        Tensor cos = unsqueeze(cs[0], 1);
        Tensor sin = unsqueeze(cs[1], 1);
        Tensor o1 = sub(mul(x1, cos), mul(x2, sin));
        Tensor o2 = add(mul(x2, cos), mul(x1, sin));
        Tensor rot = cat(2, o1, o2);
        Tensor out = rd == d ? rot : cat(2, rot, narrow(xf, 2, rd, d - rd));
        return out.to(x.dtype());
    }

    private static void put(Tensor dst, long start, Tensor src) {
        Native.copy_(narrow(dst, 0, start, src.size(0)), src);
    }

    /**
     * The layer on a chunk of tokens.
     *
     * @param x  the block input {@code [T, dim]} (bfloat16).
     * @param st the request's caches (updated).
     * @param p0 the position of the first token.
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor x, State st, int p0) {
        return forward(x, st, p0, null);
    }

    /**
     * The layer on a chunk of tokens.
     *
     * @param x    the block input {@code [T, dim]} (bfloat16).
     * @param st   the request's caches (updated).
     * @param p0   the index of the first token.
     * @param rope the rotary positions {@code [3][length of the prompt]} (time, height, width) of a request with images, or
     *             {@code null} when every axis is the index.
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor x, State st, int p0, float[][] rope) {
        long t = x.size(0);
        int nh = args.numHeads();
        int nkv = args.numKvHeads();
        int hd = args.headDim();
        int ratio = args.indexRatio();
        int ih = args.indexHeads();
        int idim = args.indexHeadDim();
        double eps = args.normEps();
        Tensor positions = rangeF(p0, t);
        Tensor[] cs = rope == null ? cosSin(positions) : cosSin3(positions3(rope, p0, t));

        Tensor qg = reshape(linear(x, qProj), t, nh, 2L * hd);
        Tensor q = rope(gemmaRms(contiguous(narrow(qg, 2, 0, hd)), qNorm, eps, hd), cs);               // [T, nh, hd]
        Tensor gate = contiguous(narrow(qg, 2, hd, hd));
        Tensor k = rope(gemmaRms(reshape(linear(x, kProj), t, nkv, hd), kNorm, eps, hd), cs);
        Tensor v = reshape(linear(x, vProj), t, nkv, hd);
        Native.copy_(narrow(st.k, 1, p0, t), o("aten::transpose.int", k, 0L, 1L));
        Native.copy_(narrow(st.v, 1, p0, t), o("aten::transpose.int", v, 0L, 1L));

        // indexer: queries, raw keys, pooled keys of the groups this chunk completes
        Tensor pq = linear(x, indexProj);                                                              // [T, (ih + 1) * idim]
        Tensor qi = rope(gemmaRms(reshape(contiguous(narrow(pq, 1, 0, (long) ih * idim)), t, ih, idim), indexQNorm, eps, idim), cs);
        put(st.raw, p0, contiguous(narrow(pq, 1, (long) ih * idim, idim)));
        int total = (int) (p0 + t);
        int g0 = Math.floorDiv(p0, ratio);
        int g1 = Math.floorDiv(total, ratio);
        if (g1 > g0) {
            int ng = g1 - g0;
            Tensor groups = reshape(narrow(st.raw, 0, (long) g0 * ratio, (long) ng * ratio), ng, ratio, idim);
            Tensor pooled = o("aten::mean.dim", f32(groups), new long[]{1}, false);                   // [ng, idim] float32
            Tensor pooledB = pooled.to(ScalarType.BFloat16);
            Tensor normed = gemmaRms(pooledB, indexKNorm, eps, idim);
            Tensor[] gcs;
            if (rope == null) {
                gcs = cosSin(o("aten::mul.Scalar", rangeF(g0, g1 - g0), (double) ratio));
            } else {
                // the pooled key sits at the rotary position of the first token of its group
                float[] flat = new float[3 * ng];
                for (int a = 0; a < 3; a++) {
                    for (int i = 0; i < ng; i++) {
                        flat[a * ng + i] = rope[a][(g0 + i) * ratio];
                    }
                }
                gcs = cosSin3(Tensor.of(flat, 3, ng).to(device()));
            }
            put(st.compressed, g0, reshape(rope(unsqueeze(normed, 1), gcs), (long) ng, idim));
        }

        // attention, ROWS queries at a time
        int blocks = g1;
        int topBlocks = Math.min(args.indexBudget() / ratio, blocks);
        java.util.List<Tensor> pieces = new java.util.ArrayList<>();
        // A row at a position below the selection width sees at most topBlocks complete groups plus its open group, so the
        // selection keeps every visible token: that row is plain causal attention (no gather, no top-k).
        int denseRows = DENSE_PREFILL ? (int) Math.max(0, Math.min(t, (long) args.indexBudget() + ratio - 1 - p0)) : 0;
        int sparseFrom = 0;
        for (int r0 = 0; r0 < denseRows; r0 += ROWS * 4) {
            int rn = Math.min(ROWS * 4, denseRows - r0);
            smile.util.AutoScope rowScope = new smile.util.AutoScope();
            Tensor.push(rowScope);
            try {
                int len = (int) (p0 + r0 + rn);
                Tensor kk = unsqueeze(narrow(st.k, 1, 0, len), 0);                                       // [1, nkv, len, hd]
                Tensor vv = unsqueeze(narrow(st.v, 1, 0, len), 0);
                Tensor qq = unsqueeze(o("aten::transpose.int", narrow(q, 0, r0, rn), 0L, 1L), 0);        // [1, nh, rn, hd]
                Tensor rowPos = narrow(positions, 0, r0, rn);
                Tensor keyPos = rangeF(0, len);
                Tensor allowed = o("aten::le.Tensor", unsqueeze(keyPos, 0), unsqueeze(rowPos, 1));       // [rn, len]
                Tensor att = o("aten::scaled_dot_product_attention", qq, kk, vv, allowed, 0.0, false, 1.0 / Math.sqrt(hd), true);
                Tensor o2 = reshape(o("aten::transpose.int", reshape(att, nh, rn, hd), 0L, 1L), rn, (long) nh * hd).to(ScalarType.BFloat16);
                Tensor gated = mul(o2, sigmoid(reshape(narrow(gate, 0, r0, rn), rn, (long) nh * hd)));
                gated.promoteToParent();
                pieces.add(gated);
            } finally {
                Tensor.pop();
            }
            sparseFrom = r0 + rn;
        }
        for (int r0 = sparseFrom; r0 < t; r0 += ROWS) {
            int rn = (int) Math.min(ROWS, t - r0);
            smile.util.AutoScope rowScope = new smile.util.AutoScope();
            Tensor.push(rowScope);
            try {
            Tensor rowPos = narrow(positions, 0, r0, rn);                                              // float positions
            Tensor nb = o("aten::floor", o("aten::div.Scalar", o("aten::add.Scalar", rowPos, 1.0), (double) ratio));   // [rn] visible blocks
            Tensor qRows = narrow(qi, 0, r0, rn);                                                      // [rn, ih, idim]
            Tensor result;
            if (blocks == 0) {
                // no complete group yet: only the open group's tokens
                result = null;
            }
            Tensor tokens;                                                                             // [rn, W] int64, -1 = none
            int w = args.indexBudget() + ratio - 1;
            Tensor tailBase = o("aten::mul.Scalar", nb, (double) ratio);
            Tensor tailOffsets = rangeF(0, ratio - 1);
            Tensor tailTok = add(unsqueeze(tailBase, 1), unsqueeze(tailOffsets, 0));                   // [rn, ratio-1]
            Tensor tailValid = o("aten::le.Tensor", tailTok, unsqueeze(rowPos, 1));
            Tensor tailIds = o("aten::where.ScalarOther", tailValid, tailTok, -1.0).to(ScalarType.Int64);
            if (topBlocks > 0) {
                Tensor comp = narrow(st.compressed, 0, 0, blocks);                                     // [B, idim]
                Tensor scores = o("aten::mm.dtype", reshape(qRows, (long) rn * ih, idim), o("aten::t", comp), ScalarType.Float);   // [rn*ih, B] float32
                scores = o("aten::sum.dim_IntList", o("aten::relu", reshape(scores, rn, ih, blocks)), new long[]{1}, false);   // [rn, B]
                Tensor blockIdx = rangeF(0, blocks);
                Tensor invisible = o("aten::ge.Tensor", unsqueeze(blockIdx, 0), unsqueeze(nb, 1));
                scores = o("aten::masked_fill.Scalar", scores, invisible, Double.NEGATIVE_INFINITY);
                Tensor[] tk = many("aten::topk", scores, (long) topBlocks, 1L, true, false);
                Tensor ok = o("aten::isfinite", tk[0]);                                                  // [rn, topBlocks]
                Tensor offs = rangeL(ratio);
                Tensor tok = add(unsqueeze(o("aten::mul.Scalar", tk[1], (long) ratio), 2), unsqueeze(unsqueeze(offs, 0), 0));    // [rn, topBlocks, ratio]
                tok = o("aten::where.ScalarOther", unsqueeze(ok, 2).expand(rn, topBlocks, ratio), tok, -1L);
                tokens = cat(1, reshape(tok, rn, (long) topBlocks * ratio), tailIds);
            } else {
                tokens = tailIds;
            }
            Tensor fusedAtt = FUSED_SPARSE && nh == 8 * nkv && hd == 256
                    ? Native.qwen4SparsePrefill(narrow(q, 0, r0, rn), st.k, st.v, tokens, 1.0 / Math.sqrt(hd)) : null;
            if (fusedAtt != null) {
                Tensor o2 = reshape(fusedAtt, rn, (long) nh * hd);
                Tensor gated = mul(o2, sigmoid(reshape(narrow(gate, 0, r0, rn), rn, (long) nh * hd)));
                gated.promoteToParent();
                pieces.add(gated);
                continue;
            }
            Tensor valid = o("aten::ge.Scalar", tokens, 0L);                                           // [rn, W']
            Tensor safe = o("aten::clamp", tokens, 0L, null);
            long wn = tokens.size(1);
            Tensor flat = reshape(safe, (long) rn * wn);
            Tensor kt = reshape(o("aten::index_select", st.k, 1L, flat), (long) nkv * rn, wn, hd);       // [nkv * rn, W, hd]
            Tensor vt = reshape(o("aten::index_select", st.v, 1L, flat), (long) nkv * rn, wn, hd);
            int per = nh / nkv;
            Tensor qq = reshape(o("aten::transpose.int", reshape(narrow(q, 0, r0, rn), rn, nkv, per, hd), 0L, 1L), (long) nkv * rn, per, hd);
            Tensor sc = o("aten::mul.Scalar", o("aten::bmm.dtype", qq, o("aten::transpose.int", kt, 1L, 2L), ScalarType.Float), 1.0 / Math.sqrt(hd));   // [nkv*rn, per, W] float32
            Tensor mask = reshape(unsqueeze(valid, 0).expand(nkv, rn, wn), (long) nkv * rn, 1, wn);
            sc = o("aten::masked_fill.Scalar", sc, o("aten::logical_not", mask), Double.NEGATIVE_INFINITY);
            Tensor pr = o("aten::softmax.int", sc, 2L, null);
            Tensor att = o("aten::bmm.dtype", pr.to(ScalarType.BFloat16), vt, ScalarType.Float);                   // [nkv*rn, per, hd]
            Tensor o2 = reshape(o("aten::transpose.int", reshape(att, nkv, rn, per, hd), 0L, 1L), rn, (long) nh * hd).to(ScalarType.BFloat16);
            Tensor gated = mul(o2, sigmoid(reshape(narrow(gate, 0, r0, rn), rn, (long) nh * hd)));
            gated.promoteToParent();
            pieces.add(gated);
            } finally {
                Tensor.pop();
            }
        }
        Tensor outAll = pieces.size() == 1 ? pieces.get(0) : cat(0, pieces.toArray(new Tensor[0]));
        return linear(outAll, oProj);
    }

    private static final boolean FUSED_SPARSE = System.getenv("SMILE_QWEN4_FUSED_SPARSE_OFF") == null;
    private static final boolean DENSE_PREFILL = System.getenv("SMILE_QWEN4_DENSE_PREFILL_OFF") == null;

    /** {@code SMILE_QWEN4_ATTN_UNFUSED=1} runs the decode token through the generic operators. */
    static volatile boolean fusedDecode = System.getenv("SMILE_QWEN4_ATTN_UNFUSED") == null;

    /** The decode token with the fused kernels (about 12 launches instead of 150); {@code null} when unsupported. */
    private Tensor decodeFused(Tensor x, State st, Tensor posL, Tensor ropeF, int blocks, int topBlocks) {
        int nh = args.numHeads();
        int hd = args.headDim();
        int ratio = args.indexRatio();
        if (invFreq == null) {
            cosSin(rangeF(0, 1));                                                                // creates invFreq
        }
        Tensor qg = linear(x, qProj);                                                              // [1, nh * 2 * hd]
        Tensor kp = linear(x, kProj);
        Tensor vp = linear(x, vProj);
        Tensor pq = linear(x, indexProj);
        Tensor[] prep = Native.q4DecodePrep(qg, kp, vp, pq, qNorm, kNorm, indexQNorm, invFreq, ropeF, posL, st.k, st.v, st.raw,
                args.ropeDim(), args.normEps());
        if (prep == null) {
            return null;
        }
        if (!Native.q4IndexPool(st.raw, st.compressed, posL, ropeF, indexKNorm, invFreq, ratio, args.ropeDim(), args.normEps())) {
            return null;
        }
        Tensor scores = Native.q4IndexScores(prep[1], st.compressed, posL, blocks, ratio);
        if (scores == null) {
            return null;
        }
        Tensor[] tk = many("aten::topk", scores, (long) topBlocks, 1L, true, false);
        Tensor tokens = Native.q4DecodeTokens(tk[0], tk[1], posL, topBlocks, ratio);
        if (tokens == null) {
            return null;
        }
        Tensor att = Native.qwen4SparsePrefill(reshape(prep[0], 1, nh, hd), st.k, st.v, tokens, 1.0 / Math.sqrt(hd),
                qg, hd, (long) nh * 2 * hd, 2L * hd);
        if (att == null) {
            return null;
        }
        return linear(reshape(att, 1, (long) nh * hd), oProj);
    }

    /** Creates the constants of the decode step (outside a CUDA graph capture, they come from the host). */
    void ensureConstants(State st) {
        if (st.blockIds != null) {
            return;
        }
        int ratio = args.indexRatio();
        st.blockIds = keep(rangeL(st.capBlocks));
        st.tokenOffsets = keep(rangeL(ratio));
        st.tailOffsets = keep(rangeL(ratio - 1));
        long[] last = new long[ratio];
        for (int i = 0; i < ratio; i++) {
            last[i] = i - (ratio - 1);
        }
        st.lastFour = keep(Tensor.of(last).to(device()));
        st.scratchSlot = keep(Tensor.of(new long[]{st.capBlocks}).to(device()));
    }

    /**
     * One decode token with shapes that do not depend on the position (so that the step can be captured in a CUDA graph):
     * the scores run over all {@code capBlocks} compressed keys, masked beyond the visible ones, the top blocks and the
     * tail make a fixed-width selection, and every cache write goes through a device-side index.
     *
     * @param x     the block input {@code [1, dim]}.
     * @param st    the request's caches.
     * @param posF  the position of the token, float32 {@code [1]} on the device.
     * @param posL  the position, int64 {@code [1]}.
     * @param ropeF the rotary position (the position plus the offset of a request with images), float32 {@code [1]}.
     * @return {@code [1, dim]} bfloat16.
     */
    Tensor decode(Tensor x, State st, Tensor posF, Tensor posL, Tensor ropeF) {
        ensureConstants(st);
        int nh = args.numHeads();
        int nkv = args.numKvHeads();
        int hd = args.headDim();
        int ratio = args.indexRatio();
        int ih = args.indexHeads();
        int idim = args.indexHeadDim();
        double eps = args.normEps();
        int blocks = st.capBlocks;
        int topBlocks = Math.min(args.indexBudget() / ratio, blocks);
        if (fusedDecode && topBlocks > 0 && nh == 8 * nkv && hd == 256 && idim == 128 && smile.torch.Native.q4DecodeAvailable()) {
            Tensor fast = decodeFused(x, st, posL, ropeF, blocks, topBlocks);
            if (fast != null) {
                return fast;
            }
        }
        Tensor[] cs = cosSin(ropeF);

        Tensor qg = reshape(linear(x, qProj), 1, nh, 2L * hd);
        Tensor q = rope(gemmaRms(contiguous(narrow(qg, 2, 0, hd)), qNorm, eps, hd), cs);               // [1, nh, hd]
        Tensor gate = contiguous(narrow(qg, 2, hd, hd));
        Tensor k = rope(gemmaRms(reshape(linear(x, kProj), 1, nkv, hd), kNorm, eps, hd), cs);
        Tensor v = reshape(linear(x, vProj), 1, nkv, hd);
        o("aten::index_copy_", st.k, 1L, posL, o("aten::transpose.int", k, 0L, 1L));
        o("aten::index_copy_", st.v, 1L, posL, o("aten::transpose.int", v, 0L, 1L));

        Tensor pq = linear(x, indexProj);
        Tensor qi = rope(gemmaRms(reshape(contiguous(narrow(pq, 1, 0, (long) ih * idim)), 1, ih, idim), indexQNorm, eps, idim), cs);
        o("aten::index_copy_", st.raw, 0L, posL, contiguous(narrow(pq, 1, (long) ih * idim, idim)));
        // the group that ends at this token (only a real group when (pos + 1) % ratio == 0, else it goes to the scratch row)
        Tensor lastIdx = o("aten::clamp", add(posL, st.lastFour), 0L, null);                           // [ratio]
        Tensor groupRows = o("aten::index_select", st.raw, 0L, lastIdx);                               // [ratio, idim]
        Tensor pooled = o("aten::mean.dim", f32(groupRows), new long[]{0}, true).to(ScalarType.BFloat16);   // [1, idim]
        Tensor pnorm = gemmaRms(pooled, indexKNorm, eps, idim);
        Tensor gpos = o("aten::clamp", o("aten::sub.Scalar", ropeF, (double) (ratio - 1)), 0.0, null);
        Tensor roped = reshape(rope(unsqueeze(pnorm, 1), cosSin(gpos)), 1, idim);
        Tensor nbF = o("aten::floor", o("aten::div.Scalar", o("aten::add.Scalar", posF, 1.0), (double) ratio));
        Tensor nbL = nbF.to(ScalarType.Int64);                                                          // visible blocks [1]
        Tensor boundary = o("aten::eq.Scalar", o("aten::sub.Tensor", o("aten::add.Scalar", posL, 1L), o("aten::mul.Scalar", nbL, (long) ratio)), 0L);
        Tensor slot = o("aten::where.self", boundary, o("aten::sub.Scalar", nbL, 1L), st.scratchSlot);
        o("aten::index_copy_", st.compressed, 0L, slot, roped);

        Tensor tokens;
        Tensor tailBase = o("aten::mul.Scalar", nbL, (long) ratio);                                     // [1]
        Tensor tailTok = add(unsqueeze(tailBase, 1), unsqueeze(st.tailOffsets, 0));                     // [1, ratio-1]
        Tensor tailValid = o("aten::le.Tensor", tailTok, unsqueeze(posL, 1));
        Tensor tailIds = o("aten::where.ScalarOther", tailValid, tailTok, -1L);
        if (topBlocks > 0) {
            Tensor comp = narrow(st.compressed, 0, 0, blocks);
            Tensor scores = o("aten::matmul", reshape(qi, ih, idim), o("aten::t", comp));               // [ih, blocks]
            scores = o("aten::sum.dim_IntList", o("aten::relu", f32(scores)), new long[]{0}, true);   // [1, blocks]
            Tensor invisible = o("aten::ge.Tensor", unsqueeze(st.blockIds, 0), unsqueeze(nbL, 1));
            scores = o("aten::masked_fill.Scalar", scores, invisible, Double.NEGATIVE_INFINITY);
            Tensor[] tk = many("aten::topk", scores, (long) topBlocks, 1L, true, false);
            Tensor ok = o("aten::isfinite", tk[0]);                                                     // [1, topBlocks]
            Tensor tok = add(unsqueeze(o("aten::mul.Scalar", tk[1], (long) ratio), 2), unsqueeze(unsqueeze(st.tokenOffsets, 0), 0));
            tok = o("aten::where.ScalarOther", unsqueeze(ok, 2).expand(1, topBlocks, ratio), tok, -1L);
            tokens = cat(1, reshape(tok, 1, (long) topBlocks * ratio), tailIds);
        } else {
            tokens = tailIds;
        }
        Tensor valid = o("aten::ge.Scalar", tokens, 0L);
        long wn = tokens.size(1);
        Tensor flat = reshape(o("aten::clamp", tokens, 0L, null), wn);
        Tensor kt = o("aten::index_select", st.k, 1L, flat);                                           // [nkv, W, hd]
        Tensor vt = o("aten::index_select", st.v, 1L, flat);
        int per = nh / nkv;
        Tensor qq = reshape(q, nkv, per, hd);
        Tensor sc = o("aten::mul.Scalar", o("aten::bmm.dtype", qq, o("aten::transpose.int", kt, 1L, 2L), ScalarType.Float), 1.0 / Math.sqrt(hd));   // [nkv, per, W]
        Tensor mask = reshape(unsqueeze(valid, 1).expand(1, nkv, wn), nkv, 1, wn);
        sc = o("aten::masked_fill.Scalar", sc, o("aten::logical_not", mask), Double.NEGATIVE_INFINITY);
        Tensor att = o("aten::bmm.dtype", o("aten::softmax.int", sc, 2L, null).to(ScalarType.BFloat16), vt, ScalarType.Float);   // [nkv, per, hd]
        Tensor out = mul(reshape(att, 1, (long) nh * hd).to(ScalarType.BFloat16), sigmoid(reshape(gate, 1, (long) nh * hd)));
        return linear(out, oProj);
    }
}
