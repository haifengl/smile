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
import smile.torch.Native;

import static smile.llm.model.mistral.Mx.*;

/**
 * Mistral 5 sparse attention ("DSA"): several query heads share one key/value head, and each position attends to
 * the {@code topk} positions picked by a small multi-head indexer. Keys, values and indexer keys are cached in fp8.
 *
 * <p>One sequence at a time. Positions are scored and attend in small batches; the reference path
 * ({@code SMILE_MISTRAL_REFERENCE_DSA=1}) takes one Java step per position.
 *
 * @author Haifeng Li
 */
final class Mistral5Dsa {
    /** Scores are computed for this many query positions at once. */
    private static final int SCORE_CHUNK = 64;
    /** Positions that attend together; each gathers {@code topk} keys and values. */
    private static final int ATTEND_CHUNK = 32;
    /** A batch takes up to this many positions while their scores stay within {@link #SCORES_PER_BATCH}. */
    private static final int ATTEND_CHUNK_MAX = 128;
    private static final long SCORES_PER_BATCH = 4L << 20;
    private static final boolean REFERENCE = "1".equals(System.getenv("SMILE_MISTRAL_REFERENCE_DSA"));

    /** Positions a cache holds at first; it doubles when full. */
    private static final long MIN_CAPACITY = 4096;

    /**
     * The cache of one sequence in one layer: the fp8 keys and values, kept in bfloat16 which holds them exactly, in
     * buffers of a power-of-two capacity. Positions from {@code length} on hold stale or zero rows that are never
     * selected.
     */
    static final class State implements AutoCloseable {
        private Tensor key, value, indexKey, positions;
        private long capacity;
        private long length;

        /** The number of positions the buffers hold. */
        long capacity() {
            return capacity;
        }

        /** Grows the buffers to hold {@code size} positions; their addresses change when they grow. */
        void reserve(long size, Device device, long keyDim, long valueDim, long indexDim) {
            if (size <= capacity) {
                return;
            }
            long next = Math.max(MIN_CAPACITY, Long.highestOneBit(size - 1) << 1);
            Tensor k = buffer(key, next, keyDim, device);
            Tensor v = buffer(value, next, valueDim, device);
            Tensor i = buffer(indexKey, next, indexDim, device);
            release();
            key = k;
            value = v;
            indexKey = i;
            positions = keep(positions(next, device));
            capacity = next;
        }

        /** {@code [0, count)} as int64 on the device. */
        private static Tensor positions(long count, Device device) {
            long[] values = new long[Math.toIntExact(count)];
            java.util.Arrays.setAll(values, i -> i);
            return Tensor.of(values, count).to(device);
        }

        /** A zeroed buffer of {@code rows} rows that starts with the rows in use of {@code old}. */
        private Tensor buffer(Tensor old, long rows, long width, Device device) {
            Tensor t = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.BFloat16).device(device), rows, width));
            if (old != null && length > 0) {
                try (Tensor head = narrow(t, 0, 0, length); Tensor used = narrow(old, 0, 0, length)) {
                    Native.copy_(head, used);
                }
            }
            return t;
        }

        /** The number of positions held. */
        long length() {
            return length;
        }

        /** Forgets the positions from {@code count} on. */
        void truncate(long count) {
            length = count;
        }

        /** Counts positions written by a replayed graph. */
        void advance(long count) {
            length += count;
        }

        /** Makes the cache that of an empty sequence, keeping the buffers. */
        void reset() {
            length = 0;
        }

        private void release() {
            if (key != null) {
                key.close();
                value.close();
                indexKey.close();
                positions.close();
                key = null;
                value = null;
                indexKey = null;
                positions = null;
            }
        }

        @Override
        public void close() {
            release();
            capacity = 0;
            length = 0;
        }
    }

    private final Mistral5ModelArgs args;
    private final Tensor wq, wk, wv, wo;
    private final Tensor qNormWeight, qNormBias, kNormWeight, kNormBias;
    private final Tensor indexQ, indexK, weightsProjection;

    private final Mistral5Parallel par;

    Mistral5Dsa(DeepSeekCheckpoint ck, String prefix, Mistral5ModelArgs args, Device device, Mistral5Parallel par) {
        this.args = args;
        this.par = par;
        String p = prefix + ".attention.";
        wq = par.shard(ck, p + "wq.weight", 0, device);
        wk = weight(ck, p + "wk.weight", device);
        wv = weight(ck, p + "wv.weight", device);
        wo = par.shard(ck, p + "wo.weight", 1, device);
        qNormWeight = scoped(() -> f32(load(ck, p + "indexer.q_input_norm.weight", device)));
        qNormBias = scoped(() -> f32(load(ck, p + "indexer.q_input_norm.bias", device)));
        kNormWeight = scoped(() -> f32(load(ck, p + "indexer.k_norm.weight", device)));
        kNormBias = scoped(() -> f32(load(ck, p + "indexer.k_norm.bias", device)));
        indexQ = weight(ck, p + "indexer.wq_b.weight", device);
        indexK = weight(ck, p + "indexer.wk.weight", device);
        weightsProjection = weight(ck, p + "indexer.weights_proj.weight", device);
    }

    private static Tensor layerNorm(Tensor x, Tensor weight, Tensor bias) {
        return o("aten::layer_norm", f32(x), new long[]{weight.size(0)}, weight, bias, 1e-6, true);
    }

    /** Whether {@link #forward} runs without host loops. */
    static boolean capturable() {
        return !REFERENCE;
    }

    /** Grows a sequence's cache to hold {@code size} positions. */
    void reserve(State state, long size) {
        state.reserve(size, wq.device(), wk.size(0), wv.size(0), indexK.size(0));
    }

    /**
     * Appends new positions and attends from them: several of one sequence, or one of each of several sequences.
     *
     * <p>With {@code at} each sequence appends one position and the call does not depend on the sequence lengths: it
     * writes the row at that index and attends over the whole buffer with the later positions masked, so it can be
     * captured into a CUDA graph. The caller must have reserved room and calls {@link State#advance} after each run.
     *
     * @param x      {@code [T, dim]} bfloat16.
     * @param states the sequence caches, extended; one, or {@code T} of them.
     * @param at     {@code null}, or {@code [T]} int64 on the device: the position of each sequence's new token.
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor x, State[] states, Tensor at) {
        long t = x.size(0);
        int batch = states.length;
        long steps = t / batch;
        if (batch > 1 && steps != 1) {
            throw new IllegalArgumentException("a batch of sequences takes one position each");
        }
        int heads = par.share(args.heads());
        int headDim = args.headDim();
        int indexHeads = args.indexHeads();
        int indexDim = args.indexHeadDim();

        Tensor q = f32(reshape(linear(x, wq), t, heads, headDim));
        Tensor newKey = bf16(fp8RoundTrip(linear(x, wk), 128));
        Tensor newValue = bf16(fp8RoundTrip(linear(x, wv), 128));

        Tensor qn = bf16(layerNorm(x, qNormWeight, qNormBias));
        Tensor[] iq = fp8(reshape(linear(qn, indexQ), t, indexHeads, indexDim), indexDim);
        Tensor w = mul(mul(f32(linear(x, weightsProjection)), select(iq[1], 2, 0)),
                1.0 / Math.sqrt(indexDim) / Math.sqrt(indexHeads));
        Tensor newIndexKey = bf16(fp8RoundTrip(bf16(layerNorm(linear(x, indexK), kNormWeight, kNormBias)), indexDim));

        if (batch == 1) {
            return par.columnLinear(attend(states[0], q, iq[0], w, newKey, newValue, newIndexKey, at), wo);
        }
        Tensor[] rows = new Tensor[batch];
        for (int b = 0; b < batch; b++) {
            rows[b] = attend(states[b], narrow(q, 0, b, 1), narrow(iq[0], 0, b, 1), narrow(w, 0, b, 1),
                    narrow(newKey, 0, b, 1), narrow(newValue, 0, b, 1), narrow(newIndexKey, 0, b, 1),
                    at == null ? null : narrow(at, 0, b, 1));
        }
        return par.columnLinear(cat(0, rows), wo);
    }

    /** Appends the new positions of one sequence and returns {@code [T, heads * headDim]} bfloat16. */
    private Tensor attend(State state, Tensor q, Tensor indexQuery, Tensor w, Tensor newKey, Tensor newValue,
                          Tensor newIndexKey, Tensor at) {
        long t = q.size(0);
        long heads = q.size(1);
        long headDim = q.size(2);
        long past = state.length;
        long n;
        Tensor last;        // [T] the positions of the new tokens
        if (at == null) {
            n = past + t;
            reserve(state, n);
            Native.copy_(narrow(state.key, 0, past, t), newKey);
            Native.copy_(narrow(state.value, 0, past, t), newValue);
            Native.copy_(narrow(state.indexKey, 0, past, t), newIndexKey);
            state.length = n;
            last = narrow(state.positions, 0, past, t);
        } else {
            n = state.capacity;
            o("aten::index_copy_", state.key, 0L, at, newKey);
            o("aten::index_copy_", state.value, 0L, at, newValue);
            o("aten::index_copy_", state.indexKey, 0L, at, newIndexKey);
            last = at;
        }
        Tensor key = narrow(state.key, 0, 0, n);
        Tensor value = narrow(state.value, 0, 0, n);
        Tensor indexKey = narrow(state.indexKey, 0, 0, n);

        if (!REFERENCE) {
            return batched(q, indexQuery, w, key, value, indexKey, narrow(state.positions, 0, 0, n), last);
        }
        Tensor[] rows = new Tensor[(int) t];
        for (long a = 0; a < t; a += SCORE_CHUNK) {
            long from = a;
            long count = Math.min(t - a, SCORE_CHUNK);
            Tensor[] out = scopedAll(() -> {
                Tensor score = einsum("thd,sd->ths", narrow(indexQuery, 0, from, count), f32(indexKey));
                score = mul(o("aten::relu", score), unsqueeze(narrow(w, 0, from, count), 2));
                score = o("aten::sum.dim_IntList", score, new long[]{1}, false);        // [count, n]
                Tensor[] result = new Tensor[(int) count];
                for (int i = 0; i < count; i++) {
                    long position = from + i;
                    long visible = past + position + 1;
                    Tensor s = narrow(select(score, 0, i), 0, 0, visible);
                    Tensor selected = Aten.call("aten::topk", s, Math.min(args.indexTopk(), visible), -1L, true, true)[1];
                    Tensor k = f32(o("aten::index_select", key, 0L, selected));
                    Tensor v = f32(o("aten::index_select", value, 0L, selected));
                    Tensor logits = mul(einsum("hd,sd->hs", select(q, 0, position), k), 1.0 / Math.sqrt(headDim));
                    result[i] = o("aten::matmul", o("aten::softmax.int", logits, -1L), v);       // [heads, headDim]
                }
                return new Tensor[]{stack(0, result)};
            });
            for (int i = 0; i < count; i++) {
                rows[(int) from + i] = select(out[0], 0, i);
            }
        }
        return bf16(reshape(stack(0, rows), t, heads * headDim));
    }

    /** {@code [T, heads * headDim]} bfloat16: selection and attention for a batch of positions at a time. */
    private Tensor batched(Tensor q, Tensor indexQuery, Tensor w, Tensor key, Tensor value, Tensor indexKey,
                           Tensor positions, Tensor last) {
        long t = q.size(0);
        long heads = q.size(1);
        long headDim = q.size(2);
        long indexHeads = indexQuery.size(1);
        long n = key.size(0);
        long k = Math.min(args.indexTopk(), n);
        // larger batches are faster; a long cache takes smaller ones, which bound the memory of the scores
        long size = Math.max(ATTEND_CHUNK, Math.min(ATTEND_CHUNK_MAX, SCORES_PER_BATCH / n));
        Tensor[] chunks = new Tensor[(int) ((t + size - 1) / size)];
        for (int c = 0; c < chunks.length; c++) {
            long from = c * size;
            long count = Math.min(t - from, size);
            chunks[c] = scopedAll(() -> {
                // the codes and keys are exact in bfloat16; the products are summed in float32
                Tensor queries = bf16(reshape(narrow(indexQuery, 0, from, count), count * indexHeads, -1));
                Tensor score = o("aten::mm.dtype", queries, o("aten::t", indexKey), ScalarType.Float);
                score = mul(o("aten::relu", reshape(score, count, indexHeads, n)),
                        unsqueeze(narrow(w, 0, from, count), 2));
                score = o("aten::sum.dim_IntList", score, new long[]{1}, false);        // [count, n]
                // a position sees itself and the positions before it
                Tensor future = o("aten::gt.Tensor", unsqueeze(positions, 0), unsqueeze(narrow(last, 0, from, count), 1));
                score = o("aten::masked_fill.Scalar", score, future, Double.NEGATIVE_INFINITY);
                Tensor[] top = Aten.call("aten::topk", score, k, -1L, true, true);
                // Attend in the order of the positions, not of the scores: the last bits of a score depend on the shape of
                // the product, and near ties would then change the order of the sums, which the model amplifies.
                Tensor ordered = Aten.call("aten::sort", top[1], -1L, false)[0];
                // with fewer than k visible positions the selection is filled with future ones, masked out below
                Tensor unseen = o("aten::gt.Tensor", ordered, unsqueeze(narrow(last, 0, from, count), 1));
                Tensor selected = reshape(ordered, -1);
                Tensor keys = f32(reshape(o("aten::index_select", key, 0L, selected), count, k, headDim));
                Tensor values = f32(reshape(o("aten::index_select", value, 0L, selected), count, k, headDim));
                Tensor logits = mul(o("aten::matmul", narrow(q, 0, from, count), keys.transpose(1, 2)),
                        1.0 / Math.sqrt(headDim));
                logits = o("aten::masked_fill.Scalar", logits, unsqueeze(unseen, 1), Double.NEGATIVE_INFINITY);
                Tensor out = o("aten::matmul", o("aten::softmax.int", logits, -1L), values);   // [count, heads, headDim]
                return new Tensor[]{bf16(reshape(out, count, heads * headDim))};
            })[0];
        }
        return cat(0, chunks);
    }
}
