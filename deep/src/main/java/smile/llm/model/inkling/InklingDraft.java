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
package smile.llm.model.inkling;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static smile.llm.model.inkling.Ix.*;

/**
 * The Inkling-2 DSpark draft ({@code mtp.safetensors}): a block of the last committed token (the anchor) and
 * {@code block - 1} mask rows runs through three dense transformer layers whose attention reads key/value rows computed
 * from the target's features (four taps of the looped forward, mixed per layer by learned weights and RMS-normalized);
 * a recurrent (RNN) Markov head turns the block's hidden rows into {@code block - 1} draft tokens, each conditioned on the
 * previous one. Follows the vLLM implementation ({@code inkling2/nvidia/dspark.py}); the numerics round to bf16 where
 * the reference does.
 *
 * @author Haifeng Li
 */
public final class InklingDraft {
    /** Hyperparameters of {@code mtp_config}. */
    record Config(int hidden, int layers, int heads, int kvHeads, int headDim, int intermediate, double eps, double ropeTheta,
                  int[] local, int window, int block, int rank, int[] taps) {
        /** Whether a layer is a sliding-window one. */
        boolean isLocal(int layer) {
            for (int l : local) {
                if (l == layer) {
                    return true;
                }
            }
            return false;
        }

        /** Slots of the ring of a sliding layer ({@link DraftRing#rows}). */
        int ringRows() {
            return DraftRing.rows(window, block);
        }
    }

    /** Per-request draft state: the context key/value caches {@code [layers][kvHeads, capacity, headDim]} and the last tap. */
    static final class State implements AutoCloseable {
        final Tensor[] k, v;
        int capacity;
        /** Positions {@code [0, absorbed)} have context rows. */
        int absorbed;
        /** The four taps {@code [4, D]} of the position {@code absorbed - 1} (feeds the Markov head). */
        Tensor lastTap;
        /** Drafts already computed for the next anchor (by the graphed round), or {@code null}. */
        int[] pending;
        /** Bytes of the model's draft budget this context holds (maintained by the owner; {@code 0} if not budgeted). */
        long reserved;
        /** Which layers keep a ring of {@link Config#ringRows()} slots instead of one row per position. */
        final boolean[] ringLayer;
        /** Sharded draft: this context's slice on every rank ({@code peers[r]} lives on rank {@code r}; this is rank 0's), else {@code null}. */
        State[] peers;

        State(Config c, int capacity, Device device) {
            this(c, capacity, device, false);
        }

        State(Config c, int capacity, Device device, boolean ring) {
            this.capacity = capacity;
            k = new Tensor[c.layers()];
            v = new Tensor[c.layers()];
            ringLayer = new boolean[c.layers()];
            try {
                for (int i = 0; i < k.length; i++) {
                    ringLayer[i] = ring && c.isLocal(i);
                    int rows = ringLayer[i] ? c.ringRows() : capacity;
                    k[i] = keep(zeros(device, ScalarType.BFloat16, c.kvHeads(), rows, c.headDim()));
                    v[i] = keep(zeros(device, ScalarType.BFloat16, c.kvHeads(), rows, c.headDim()));
                }
            } catch (Throwable t) {
                close();
                throw t;
            }
        }

        /** Ensures the draft context caches can hold at least {@code required} positions, growing on demand. */
        void ensureCapacity(int required, int maxCapacity) {
            if (required <= capacity) {
                return;
            }
            grow(InklingState.nextCapacity(capacity, required, maxCapacity));
        }

        /** Grows the draft context caches in place to {@code newCapacity} positions, one tensor at a time. */
        void grow(int newCapacity) {
            if (newCapacity <= capacity) {
                return;
            }
            int live = Math.min(absorbed, capacity);
            for (int i = 0; i < k.length; i++) {
                if (ringLayer[i]) {
                    continue;                  // a ring has a fixed size
                }
                k[i] = growTensor(k[i], live, newCapacity);
                v[i] = growTensor(v[i], live, newCapacity);
            }
            capacity = newCapacity;
        }

        private static Tensor growTensor(Tensor old, int live, int newCap) {
            Tensor fresh = keep(zeros(old.device(), old.dtype(), old.size(0), newCap, old.size(2)));
            if (live > 0) {
                try {
                    inScope(() -> o("aten::copy_", narrow(fresh, 1, 0, live), narrow(old, 1, 0, live)));
                } catch (Throwable t) {
                    fresh.close();
                    throw t;
                }
            }
            old.close();
            return fresh;
        }

        /** Device addresses of the caches: K and V of every layer, then the capacity ({@code 2 * layers + 1} values). */
        long[] pointers() {
            long[] t = new long[2 * k.length + 1];
            for (int i = 0; i < k.length; i++) {
                t[2 * i] = smile.torch.InklingNative.dataPtr(k[i]);
                t[2 * i + 1] = smile.torch.InklingNative.dataPtr(v[i]);
            }
            t[2 * k.length] = capacity;
            return t;
        }

        @Override
        public void close() {
            for (int i = 0; i < k.length; i++) {
                if (k[i] != null) {
                    k[i].close();
                    k[i] = null;
                }
                if (v[i] != null) {
                    v[i].close();
                    v[i] = null;
                }
            }
            if (lastTap != null) {
                lastTap.close();
                lastTap = null;
            }
        }
    }

    private final Config c;
    /** This rank's share when the draft is sharded over the target's ranks ({@link InklingShard#SINGLE} otherwise). */
    private final InklingShard shard;
    /** Sharded draft: the slice of every rank ({@code slices[r]} lives on rank {@code r}); this object is {@code slices[0]}. */
    private InklingDraft[] slices;
    /** Sharded draft: runs a task on every rank's thread. */
    private InklingRanks ranks;
    private boolean ring = Boolean.parseBoolean(System.getProperty("smile.inkling.draft.ring", "true"));
    private final InklingModelArgs args;
    private final Device device;
    private final int vocab;
    private final Tensor embed, embedNorm, unembed;
    private final InklingFp8 unembed8;
    private final Tensor[][] layer;       // per layer: qkv, kvCtx, o, gateUp, down (bf16); input, post, dflare, qNorm, kNorm, kNormCtx (f32)
    private final Tensor alpha;           // softmax(fuse_weight) [layers + 1, taps] f32
    private final Tensor maskEmbed, finalNorm, markovDflare;
    private final Tensor markovW1, rnnState, rnnCtx, rnnBias, foldWeight, foldBias;
    /** MXFP8 copy of the fold weight for the graphed round (null when disabled). */
    private final InklingFp8 fold8;
    /** Which draft head matrices run in MXFP8: {@code base}, {@code fold}, both or neither (the default). */
    private static final String DRAFT_FP8 = System.getProperty("smile.inkling.draft.fp8", "");
    private final float[] invFreq;

    private static final int QKV = 0, KV_CTX = 1, O = 2, GATE_UP = 3, DOWN = 4, IN = 5, POST = 6, DFLARE = 7, QN = 8, KN = 9, KNC = 10;

    /** A rank's slice of a checkpoint matrix: {@code part} of {@code parts} equal blocks along {@code dim}, as an own copy. */
    private static Tensor block(Tensor w, int dim, int index, int size) {
        return contiguous(narrow(w, dim, (long) index * size, size)).copy();
    }

    private InklingDraft(Config global, InklingModel model, Device device, Map<String, Tensor> t) {
        this(global, model, device, t, InklingShard.SINGLE);
    }

    private InklingDraft(Config global, InklingModel model, Device device, Map<String, Tensor> t, InklingShard shard) {
        this.shard = shard;
        int size = shard.size(), rk = shard.rank();
        // a slice has its share of the query heads (with their key/value head) and of the FFN columns; everything else is whole
        Config c = size == 1 ? global : new Config(global.hidden(), global.layers(), shard.part(global.heads()),
                shard.part(global.kvHeads()), global.headDim(), shard.part(global.intermediate()), global.eps(), global.ropeTheta(),
                global.local(), global.window(), global.block(), global.rank(), global.taps());
        this.c = c;
        this.args = model.args;
        this.device = device;
        this.vocab = args.unpaddedVocabSize();
        boolean sameDevice = model.embed.device().equals(device);
        this.embed = sameDevice ? model.embed : keep(model.embed.to(device));
        this.embedNorm = sameDevice ? model.embedNorm : keep(model.embedNorm.to(device));
        this.unembed = sameDevice ? model.unembed : keep(model.unembed.to(device));
        this.unembed8 = sameDevice ? model.unembed8
                : (InklingFp8.enabled() && DRAFT_FP8.contains("base") ? InklingFp8.quantize(this.unembed) : null);
        layer = new Tensor[c.layers()][];
        for (int i = 0; i < c.layers(); i++) {
            String p = "layers." + i + ".";
            String a = p + "self_attn.";
            int qw = c.heads() * c.headDim(), kw = c.kvHeads() * c.headDim();
            layer[i] = new Tensor[]{
                    keep(cat(0, block(t.get(a + "q_proj.weight"), 0, rk, qw), block(t.get(a + "k_proj.weight"), 0, rk, kw),
                            block(t.get(a + "v_proj.weight"), 0, rk, kw))),
                    keep(cat(0, block(t.get(a + "k_proj_ctx.weight"), 0, rk, kw), block(t.get(a + "v_proj_ctx.weight"), 0, rk, kw))),
                    keep(size == 1 ? t.get(a + "o_proj.weight") : block(t.get(a + "o_proj.weight"), 1, rk, qw)),
                    keep(cat(0, block(t.get(p + "mlp.gate_proj.weight"), 0, rk, c.intermediate()),
                            block(t.get(p + "mlp.up_proj.weight"), 0, rk, c.intermediate()))),
                    keep(size == 1 ? t.get(p + "mlp.down_proj.weight") : block(t.get(p + "mlp.down_proj.weight"), 1, rk, c.intermediate())),
                    keep(f32(t.get(p + "input_layernorm.weight"))), keep(f32(t.get(p + "post_attention_layernorm.weight"))),
                    keep(f32(t.get(p + "dflare_norm.weight"))), keep(f32(t.get(a + "q_norm.weight"))),
                    keep(f32(t.get(a + "k_norm.weight"))), keep(f32(t.get(a + "k_norm_ctx.weight")))};
            if (size > 1) {
                // the slices are own copies: free the full-size matrices now (each rank loads the whole file)
                for (String n : new String[]{a + "q_proj.weight", a + "k_proj.weight", a + "v_proj.weight", a + "k_proj_ctx.weight",
                        a + "v_proj_ctx.weight", a + "o_proj.weight", p + "mlp.gate_proj.weight", p + "mlp.up_proj.weight",
                        p + "mlp.down_proj.weight"}) {
                    t.get(n).close();
                }
            }
        }
        alpha = keep(o("aten::softmax.int", f32(t.get("fuse_weight")), -1L, null));
        maskEmbed = keep(t.get("mask_embed"));
        finalNorm = keep(f32(t.get("norm.weight")));
        markovDflare = keep(f32(t.get("markov_head.dflare_norm.weight")));
        markovW1 = keep(narrow(t.get("markov_head.markov_w1.weight"), 0, 0, vocab).copy());
        Tensor rnn = t.get("markov_head.rnn_proj.weight");
        rnnState = keep(contiguous(narrow(rnn, 1, 0, 2L * c.rank())));
        rnnCtx = keep(f32(contiguous(narrow(rnn, 1, 2L * c.rank(), 2L * c.hidden()))));
        rnnBias = keep(f32(t.get("markov_head.rnn_proj.bias")));
        // fold hidden_out into the output head: fold(latent) = latent @ (head @ W)^T + head @ b, in float64
        Tensor hw = o("aten::_to_copy", t.get("markov_head.hidden_out.weight"), ScalarType.Double);
        Tensor hb = o("aten::_to_copy", t.get("markov_head.hidden_out.bias"), ScalarType.Double);
        Tensor fw = zeros(device, ScalarType.BFloat16, vocab, c.rank());
        Tensor fb = zeros(device, ScalarType.BFloat16, vocab);
        for (int from = 0; from < vocab; from += 4096) {
            int n = Math.min(4096, vocab - from);
            Tensor head = o("aten::_to_copy", narrow(this.unembed, 0, from, n), ScalarType.Double);
            o("aten::copy_", narrow(fw, 0, from, n), o("aten::mm", head, hw).to(ScalarType.BFloat16));
            o("aten::copy_", narrow(fb, 0, from, n), o("aten::mv", head, hb).to(ScalarType.BFloat16));
            head.close();
        }
        foldWeight = keep(fw);
        foldBias = keep(fb);
        // an MXFP8 draft head saves ~0.7 ms per round but lowers the accept length (net 8% slower), so it is opt-in
        fold8 = InklingFp8.enabled() && DRAFT_FP8.contains("fold") ? InklingFp8.quantize(fw) : null;
        hw.close();
        hb.close();
        invFreq = new float[c.headDim() / 2];
        for (int i = 0; i < invFreq.length; i++) {
            invFreq[i] = (float) (1.0 / Math.pow(c.ropeTheta(), (2.0 * i) / c.headDim()));
        }
    }

    /**
     * Loads the draft of a checkpoint, if it has one.
     *
     * @param dir    checkpoint directory.
     * @param model  the target model (its embedding and output head are shared).
     * @param device the device.
     * @return the draft, or {@code null} when the checkpoint has no {@code mtp.safetensors} or {@code mtp_config}.
     * @throws IOException if the files cannot be read.
     */
    static InklingDraft load(String dir, InklingModel model, Device device) throws IOException {
        return load(dir, model, device, InklingShard.SINGLE);
    }

    /**
     * Loads one rank's slice of a checkpoint's draft ({@link InklingShard#SINGLE}: the whole draft).
     *
     * @param shard this rank's share of the draft's heads and FFN columns; the attention and FFN outputs are partial sums
     *              that every call of {@link #draft} or {@link #round} completes with an all-reduce, so all ranks must run them together.
     */
    static InklingDraft load(String dir, InklingModel model, Device device, InklingShard shard) throws IOException {
        File mtp = new File(dir, "mtp.safetensors");
        JsonNode m = new ObjectMapper().readTree(new File(dir, "config.json")).get("mtp_config");
        if (!mtp.exists() || m == null || !"rnn_hidden".equals(m.path("markov_head_type").asString(""))) {
            return null;
        }
        int[] local = new int[m.get("local_layer_ids").size()];
        for (int i = 0; i < local.length; i++) {
            local[i] = m.get("local_layer_ids").get(i).asInt();
        }
        int[] taps = new int[m.get("target_layer_ids").size()];
        for (int i = 0; i < taps.length; i++) {
            taps[i] = m.get("target_layer_ids").get(i).asInt();
        }
        Config c = new Config(m.get("hidden_size").asInt(), m.get("num_hidden_layers").asInt(), m.get("num_attention_heads").asInt(),
                m.get("num_key_value_heads").asInt(), m.get("head_dim").asInt(), m.get("intermediate_size").asInt(),
                m.get("rms_norm_eps").asDouble(), m.get("rope_theta").asDouble(), local, m.get("sliding_window_size").asInt(),
                m.get("block_size").asInt(), m.get("markov_rank").asInt(), taps);
        Set<String> names = new HashSet<>(SafeTensors.listTensors(mtp.getPath()));
        Map<String, Tensor> t = SafeTensors.read(mtp.getPath(), device, names).tensors();
        InklingDraft d = new InklingDraft(c, model, device, t, shard);
        return d;
    }

    /**
     * A copy of a request's draft context at {@code length} positions: all rows of the global layers, the last
     * {@code window + block + 8} rows of the sliding ones (all the draft's attention reads from them).
     *
     * @param k      per layer, keys {@code [kvHeads, n, headDim]} (bf16, owned by the snapshot).
     * @param v      per layer, values.
     * @param start  per layer, the position of the first stored row.
     * @param length positions covered.
     * @param bytes  device memory held.
     */
    record Snapshot(Tensor[] k, Tensor[] v, int[] start, int length, long bytes, Snapshot[] peers) implements AutoCloseable {
        Snapshot(Tensor[] k, Tensor[] v, int[] start, int length, long bytes) {
            this(k, v, start, length, bytes, null);
        }

        @Override
        public void close() {
            if (peers != null) {
                for (Snapshot p : peers) {
                    if (p != null && p != this) {
                        p.close();
                    }
                }
            }
            for (int i = 0; i < k.length; i++) {
                if (k[i] != null) {
                    k[i].close();
                    k[i] = null;
                }
                if (v[i] != null) {
                    v[i].close();
                    v[i] = null;
                }
            }
        }
    }

    /** Device bytes of a snapshot of {@code length} positions. */
    long snapshotBytes(int length) {
        long bytes = 0;
        for (int i = 0; i < c.layers(); i++) {
            long rows = isLocal(i) ? Math.min(length, c.window() + c.block() + 8) : length;
            bytes += 2L * c.kvHeads() * rows * c.headDim() * 2;
        }
        return bytes;
    }

    /**
     * Copies the context of positions {@code [0, length)} out.
     *
     * @param st     the draft state; it must have absorbed {@code length} positions.
     * @param length positions to keep.
     * @return the snapshot (the caller closes it).
     */
    Snapshot snapshot(State st, int length) {
        if (slices != null) {
            List<Snapshot> parts = everyRank(r -> slices[r].snapshotLocal(st.peers[r], length));
            Snapshot first = parts.get(0);
            return new Snapshot(first.k(), first.v(), first.start(), first.length(), first.bytes(), parts.toArray(new Snapshot[0]));
        }
        return snapshotLocal(st, length);
    }

    private Snapshot snapshotLocal(State st, int length) {
        if (st.absorbed < length) {
            throw new IllegalStateException("draft context ends at " + st.absorbed + ", the snapshot wants " + length);
        }
        // in a scope: the temporaries of the reads must stay reachable while the native copies run (the kept results survive)
        return scopedTask(() -> snapshotInScope(st, length));
    }

    private Snapshot snapshotInScope(State st, int length) {
        int layers = c.layers();
        Tensor[] ks = new Tensor[layers];
        Tensor[] vs = new Tensor[layers];
        int[] start = new int[layers];
        long bytes = 0;
        try {
            for (int i = 0; i < layers; i++) {
                int n = isLocal(i) ? Math.min(length, c.window() + c.block() + 8) : length;
                start[i] = length - n;
                if (st.ringLayer[i]) {
                    ks[i] = keep(ringRead(st.k[i], start[i], n));
                    vs[i] = keep(ringRead(st.v[i], start[i], n));
                } else {
                    ks[i] = keep(contiguous(narrow(st.k[i], 1, start[i], n)).copy());
                    vs[i] = keep(contiguous(narrow(st.v[i], 1, start[i], n)).copy());
                }
                bytes += 2L * c.kvHeads() * n * c.headDim() * 2;
            }
            return new Snapshot(ks, vs, start, length, bytes);
        } catch (Throwable t) {
            new Snapshot(ks, vs, start, length, bytes).close();
            throw t;
        }
    }

    /**
     * Loads a snapshot into an (empty) draft state: the draft then sees the reused part of the prompt.
     *
     * @param st the request's draft state.
     * @param s  the snapshot.
     */
    void restore(State st, Snapshot s) {
        if (slices != null) {
            everyRank(r -> {
                slices[r].restoreLocal(st.peers[r], s.peers()[r]);
                return null;
            });
            return;
        }
        restoreLocal(st, s);
    }

    private void restoreLocal(State st, Snapshot s) {
        if (st.absorbed != 0 || s.length > st.capacity) {
            throw new IllegalStateException("cannot restore a draft context of " + s.length + " positions into one at " + st.absorbed);
        }
        inScope(() -> {
            for (int i = 0; i < s.k.length; i++) {
                long n = s.k[i].size(1);
                if (st.ringLayer[i]) {
                    ringWrite(st.k[i], s.start[i], s.k[i]);
                    ringWrite(st.v[i], s.start[i], s.v[i]);
                } else {
                    o("aten::copy_", narrow(st.k[i], 1, s.start[i], n), s.k[i]);
                    o("aten::copy_", narrow(st.v[i], 1, s.start[i], n), s.v[i]);
                }
            }
        });
        st.absorbed = s.length;
    }

    /** Device hosting the draft weights and state caches. */
    Device device() {
        return device;
    }

    /** Bytes of draft context (K and V of every draft layer, bf16) per token. */
    static long bytesPerToken(Config c) {
        return 2L * c.layers() * c.kvHeads() * c.headDim() * 2L;
    }

    /** @return the draft context bytes per token. */
    long bytesPerToken() {
        return bytesPerToken(c);
    }

    /** Draft tokens per round ({@code block - 1}). */
    int drafts() {
        return c.block() - 1;
    }

    /** @return the hidden size of the target features the draft consumes. */
    int hidden() {
        return c.hidden();
    }

    /** Target visits whose inputs are tapped, then the final-norm output. */
    int[] taps() {
        return c.taps();
    }

    State newState(int capacity) {
        if (slices != null) {
            List<State> parts = everyRank(r -> slices[r].newStateLocal(capacity));
            State[] all = parts.toArray(new State[0]);
            all[0].peers = all;
            return all[0];
        }
        return newStateLocal(capacity);
    }

    private State newStateLocal(int capacity) {
        return new State(c, capacity, device, ring);
    }

    /** Runs a task on every rank's thread, without gradients (the caller's guard does not reach the rank threads). */
    private <T> List<T> everyRank(java.util.function.IntFunction<T> task) {
        return ranks.onRanks(r -> {
            try (var guard = Tensor.noGradGuard()) {
                return task.apply(r);
            }
        });
    }

    /** Joins the per-rank slices of a sharded draft ({@code slices[r]} was loaded on rank {@code r}); returns the one of rank 0. */
    static InklingDraft join(InklingDraft[] slices, InklingRanks ranks) {
        slices[0].slices = slices;
        slices[0].ranks = ranks;
        return slices[0];
    }

    /** @return whether the draft is split over the ranks of the target (every operation then runs on all of them). */
    boolean sharded() {
        return slices != null;
    }

    /** @return the draft of rank {@code r} (this one when not sharded). */
    InklingDraft slice(int r) {
        return slices == null ? this : slices[r];
    }

    /** @return rank {@code r}'s part of a request's context (the context itself when not sharded). */
    static State part(State st, int r) {
        return st.peers == null ? st : st.peers[r];
    }

    /** Grows a request's context to {@code capacity} positions on every rank holding a part of it. */
    void grow(State st, int capacity) {
        if (slices != null) {
            everyRank(r -> {
                st.peers[r].grow(capacity);
                return null;
            });
        } else {
            st.grow(capacity);
        }
    }

    /** Frees a request's context on every rank holding a part of it. */
    void closeState(State st) {
        if (slices != null && st.peers != null) {
            everyRank(r -> {
                st.peers[r].close();
                return null;
            });
        } else {
            st.close();
        }
    }

    /** Records that positions {@code [0, n)} have context rows (on every part). */
    static void markAbsorbed(State st, int n) {
        st.absorbed = n;
        if (st.peers != null) {
            for (State p : st.peers) {
                p.absorbed = n;
            }
        }
    }


    /**
     * Whether the sliding layers keep a ring of {@code window + block + 8} slots instead of one row per position (a fixed
     * 4 MB instead of 20 KB per token for the four sliding layers of Inkling-2-Small's draft). Set before any state is
     * created; the default is {@code smile.inkling.draft.ring}, on (4 KB instead of 20 KB per token for Inkling-2-Small's draft).
     */
    void setRing(boolean ring) {
        this.ring = ring;
        if (slices != null) {
            for (InklingDraft d : slices) {
                d.ring = ring;
            }
        }
    }

    /** @return whether new states use rings for the sliding layers. */
    boolean ring() {
        return ring;
    }

    /** Device bytes of a context state of {@code capacity} positions (rings counted at their fixed size). */
    long contextBytes(int capacity) {
        long perRow = 2L * c.kvHeads() * c.headDim() * 2L;
        long bytes = 0;
        for (int i = 0; i < c.layers(); i++) {
            bytes += perRow * (ring && c.isLocal(i) ? c.ringRows() : capacity);
        }
        return bytes;
    }

    private Tensor ringIndex(int pos0, int n) {
        return Tensor.of(DraftRing.slots(pos0, n, c.ringRows()), n).to(device);
    }

    /** Writes rows {@code [kvHeads, n, headDim]} of positions {@code pos0 ..} into a ring cache. */
    private void ringWrite(Tensor cache, int pos0, Tensor rows) {
        o("aten::index_copy_", cache, 1L, ringIndex(pos0, (int) rows.size(1)), rows);
    }

    /** Reads positions {@code pos0 .. pos0 + n - 1} of a ring cache: {@code [kvHeads, n, headDim]}. */
    private Tensor ringRead(Tensor cache, int pos0, int n) {
        return o("aten::index_select", cache, 1L, ringIndex(pos0, n));
    }

    /** The ring size passed to the kernels for a layer ({@code 0}: positions are rows). */
    private int ringFor(int layer) {
        return ring && c.isLocal(layer) ? c.ringRows() : 0;
    }

    private boolean isLocal(int layer) {
        return c.isLocal(layer);
    }

    /** {@code [n, 1, headDim / 2]} cos and sin of positions {@code start ..}. */
    private Tensor[] rope(int start, int n) {
        int half = c.headDim() / 2;
        float[] cos = new float[n * half], sin = new float[n * half];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < half; j++) {
                float angle = (start + i) * invFreq[j];
                cos[i * half + j] = (float) Math.cos(angle);
                sin[i * half + j] = (float) Math.sin(angle);
            }
        }
        return new Tensor[]{Tensor.of(cos, n, 1, half).to(device), Tensor.of(sin, n, 1, half).to(device)};
    }

    /** Neox rotary embedding of {@code [n, heads, headDim]} in float32, returned in bf16. */
    private Tensor applyRope(Tensor x, Tensor cos, Tensor sin) {
        int half = c.headDim() / 2;
        Tensor xf = f32(x);
        Tensor x1 = narrow(xf, 2, 0, half), x2 = narrow(xf, 2, half, half);
        return bf16(cat(2, sub(mul(x1, cos), mul(x2, sin)), add(mul(x2, cos), mul(x1, sin))));
    }

    /** Per-head RMSNorm with a weight, rounded to bf16 ({@code [n, heads, headDim]}). */
    private Tensor headNorm(Tensor x, Tensor w) {
        return bf16(mul(w, unweightedRms(x, c.eps())));
    }

    /** RMSNorm of the alpha-weighted sum of the taps {@code [n, taps, D]} (float32 math), bf16 {@code [n, D]}. */
    private Tensor mix(Tensor taps, int row, Tensor weight) {
        Tensor a = reshape(o("aten::select.int", alpha, 0L, (long) row), 1, -1, 1);
        Tensor mixed = o("aten::sum.dim_IntList", mul(f32(taps), a), new long[]{1}, false);
        return bf16(mul(weight, unweightedRms(mixed, c.eps())));
    }

    /**
     * Stores context key/value rows for newly processed target positions.
     *
     * @param st    the request's draft state.
     * @param taps  bf16 {@code [n, 4, D]}: the target features of positions {@code start .. start + n - 1}.
     * @param start the first position.
     */
    void absorb(State st, Tensor taps, int start) {
        int n = (int) taps.size(0);
        if (start + n > st.capacity) {
            throw new IllegalArgumentException("draft context exceeds the capacity " + st.capacity);
        }
        Tensor localTaps = taps.device().equals(device) ? taps : taps.to(device);
        Tensor[] cs = rope(start, n);
        for (int i = 0; i < c.layers(); i++) {
            // a ring keeps only the last rows of the chunk: the older ones are never read, so they are not even computed
            int first = st.ringLayer[i] ? DraftRing.skip(n, c.ringRows()) : 0;
            // pieces of a bounded number of rows, each in its own scope: the float32 working copies of a 4096-row chunk
            // (several GB for the five layers) are not all alive at once, which matters on the draft's GPU
            for (int off = first; off < n; off += absorbRows) {
                int layerIndex = i, from = off, m = Math.min(absorbRows, n - off);
                inScope(() -> absorbPiece(st, layerIndex, narrow(localTaps, 0, from, m), narrow(cs[0], 0, from, m),
                        narrow(cs[1], 0, from, m), start + from, m));
            }
        }
        st.absorbed = Math.max(st.absorbed, start + n);
        if (st.lastTap != null) {
            st.lastTap.close();
        }
        st.lastTap = keep(contiguous(o("aten::select.int", localTaps, 0L, (long) n - 1)).copy());
    }

    /** Rows of the target features per piece of {@link #absorb}. */
    private int absorbRows = Math.max(1, Integer.getInteger("smile.inkling.draft.absorb.rows", 1024));

    /** The context rows of {@code m} positions starting at {@code pos} for one draft layer. */
    private void absorbPiece(State st, int i, Tensor taps, Tensor cos, Tensor sin, int pos, int m) {
        Tensor ctx = mix(taps, i, layer[i][DFLARE]);
        Tensor kv = linear(ctx, layer[i][KV_CTX]);
        int kvw = c.kvHeads() * c.headDim();
        Tensor k = headNorm(reshape(narrow(kv, 1, 0, kvw), m, c.kvHeads(), c.headDim()), layer[i][KNC]);
        k = applyRope(k, cos, sin);
        Tensor v = reshape(narrow(kv, 1, kvw, kvw), m, c.kvHeads(), c.headDim());
        Tensor kRows = contiguous(transpose(k, 0, 1));
        Tensor vRows = contiguous(transpose(v, 0, 1));
        if (st.ringLayer[i]) {
            ringWrite(st.k[i], pos, kRows);
            ringWrite(st.v[i], pos, vRows);
        } else {
            o("aten::copy_", narrow(st.k[i], 1, pos, m), kRows);
            o("aten::copy_", narrow(st.v[i], 1, pos, m), vRows);
        }
    }

    private Tensor fusedAddNorm(Tensor[] residual, Tensor x, Tensor w) {
        Tensor sum = add(f32(residual[0]), f32(x));
        residual[0] = bf16(sum);
        return bf16(mul(w, unweightedRms(sum, c.eps())));
    }

    /**
     * Drafts {@code block - 1} tokens.
     *
     * @param st     the request's draft state (context rows up to {@code anchorPos - 1}).
     * @param anchor the last committed token, at position {@code anchorPos} (not yet processed by the target).
     * @param anchorPos its position.
     * @return the draft tokens for positions {@code anchorPos + 1 ..}.
     */
    int[] draft(State st, int anchor, int anchorPos) {
        if (slices != null) {
            return everyRank(r -> scopedTask(() -> slices[r].draftLocal(st.peers[r], anchor, anchorPos))).get(0);
        }
        return draftLocal(st, anchor, anchorPos);
    }

    private int[] draftLocal(State st, int anchor, int anchorPos) {
        if (st.absorbed < anchorPos) {
            throw new IllegalStateException("draft context ends at " + st.absorbed + ", the anchor is at " + anchorPos);
        }
        int block = c.block(), hid = c.hidden(), heads = c.heads(), kvh = c.kvHeads(), hd = c.headDim();
        Tensor[] cs = rope(anchorPos, block);
        Tensor ids = Tensor.of(new long[]{anchor}, 1).to(device);
        Tensor anchorEmbed = bf16(rms(o("aten::index_select", embed, 0L, ids), embedNorm, args.normEps()));
        Tensor x = cat(0, anchorEmbed, o("aten::expand", unsqueeze(maskEmbed, 0), new long[]{block - 1, hid}));
        Tensor[] residual = {null};
        for (int i = 0; i < c.layers(); i++) {
            Tensor[] w = layer[i];
            if (residual[0] == null) {
                residual[0] = x;
                x = rms(x, w[IN], c.eps());
            } else {
                x = fusedAddNorm(residual, x, w[IN]);
            }
            Tensor qkv = linear(x, w[QKV]);
            Tensor q = applyRope(headNorm(reshape(narrow(qkv, 1, 0, heads * hd), block, heads, hd), w[QN]), cs[0], cs[1]);
            Tensor k = applyRope(headNorm(reshape(narrow(qkv, 1, heads * hd, kvh * hd), block, kvh, hd), w[KN]), cs[0], cs[1]);
            Tensor v = reshape(narrow(qkv, 1, (heads + kvh) * hd, kvh * hd), block, kvh, hd);
            Tensor kRows = contiguous(transpose(k, 0, 1));
            Tensor vRows = contiguous(transpose(v, 0, 1));
            if (st.ringLayer[i]) {
                ringWrite(st.k[i], anchorPos, kRows);
                ringWrite(st.v[i], anchorPos, vRows);
            } else {
                o("aten::copy_", narrow(st.k[i], 1, anchorPos, block), kRows);
                o("aten::copy_", narrow(st.v[i], 1, anchorPos, block), vRows);
            }
            int end = anchorPos + block;
            int s0 = isLocal(i) ? Math.max(0, end - c.window() - block) : 0;
            long s = end - s0;
            int groups = heads / kvh;
            Tensor keySrc = st.ringLayer[i] ? ringRead(st.k[i], s0, (int) s) : narrow(st.k[i], 1, s0, s);
            Tensor valueSrc = st.ringLayer[i] ? ringRead(st.v[i], s0, (int) s) : narrow(st.v[i], 1, s0, s);
            Tensor attn = s <= attnChunk ? denseAttention(q, keySrc, valueSrc, groups, hd)
                    : chunkedAttention(q, keySrc, valueSrc, groups, hd, (int) s);              // [heads, block, hd]
            Tensor flat = reshape(contiguous(transpose(attn, 0, 1)), block, heads * hd);
            Tensor out = linear(flat, w[O]);
            shard.allReduce(out);                                                    // partial sum over this rank's heads
            x = fusedAddNorm(residual, out, w[POST]);
            Tensor gu = linear(x, w[GATE_UP]);
            Tensor g = f32(narrow(gu, 1, 0, c.intermediate())), u = f32(narrow(gu, 1, c.intermediate(), c.intermediate()));
            x = linear(bf16(mul(mul(g, sigmoid(g)), u)), w[DOWN]);
            shard.allReduce(x);                                                      // partial sum over this rank's FFN columns
        }
        Tensor hidden = bf16(mul(finalNorm, unweightedRms(add(f32(residual[0]), f32(x)), c.eps())));   // [block, D]
        Tensor rows = narrow(hidden, 0, 1, block - 1);
        Tensor base = linear(rows, unembed);                                       // bf16 [block - 1, V]
        Tensor fRnn = mix(unsqueeze(st.lastTap, 0), c.layers(), markovDflare);           // [1, D]
        Tensor ctxIn = f32(cat(1, rows, o("aten::expand", fRnn, new long[]{block - 1, hid})));
        Tensor ctx = add(o("aten::matmul", ctxIn, o("aten::t", rnnCtx)), rnnBias);       // [block - 1, 3 * rank]
        Tensor state = zeros(device, ScalarType.BFloat16, 1, c.rank());
        Tensor prev = ids;
        Tensor[] out = new Tensor[block - 1];
        int rank = c.rank();
        for (int i = 0; i < block - 1; i++) {
            Tensor inputs = cat(1, state, o("aten::index_select", markovW1, 0L, prev));          // [1, 2 * rank] bf16
            Tensor raw = add(unsqueeze(o("aten::select.int", ctx, 0L, (long) i), 0),
                    o("aten::matmul", f32(inputs), o("aten::t", f32(rnnState))));
            Tensor r = bf16(raw);
            Tensor gate = bf16(sigmoid(f32(narrow(r, 1, 0, rank))));
            Tensor cand = bf16(tanh(f32(narrow(r, 1, rank, rank))));
            Tensor keepPart = bf16(mul(f32(gate), f32(state)));
            Tensor update = bf16(mul(f32(bf16(o("aten::rsub.Scalar", f32(gate), 1.0))), f32(cand)));
            Tensor latent = bf16(tanh(f32(narrow(r, 1, 2L * rank, rank))));
            state = bf16(add(f32(keepPart), f32(update)));
            Tensor bias = o("aten::addmm", unsqueeze(foldBias, 0), latent, o("aten::t", foldWeight));
            Tensor sum = bf16(add(f32(narrow(base, 0, i, 1)), f32(bias)));
            Tensor capped = o("aten::mul.Scalar", o("aten::tanh", o("aten::div.Scalar", sum, args.finalLogitSoftcap())), args.finalLogitSoftcap());
            prev = reshape(o("aten::argmax", capped, -1L, false), 1);
            out[i] = prev;
        }
        long[] tokens = cat(0, out).to(Device.CPU()).longArray();
        int[] result = new int[tokens.length];
        for (int i = 0; i < result.length; i++) {
            result[i] = (int) tokens[i];
        }
        return result;
    }

    /** Keys per step of the chunked attention of the eager draft (a longer context is not expanded in float32 at once). */
    private int attnChunk = Integer.getInteger("smile.inkling.draft.attn.chunk", 8192);

    /** Sets the key chunk of the eager draft's attention (for tests; the default is {@code smile.inkling.draft.attn.chunk}). */
    void setAttnChunk(int chunk) {
        this.attnChunk = Math.max(1, chunk);
    }

    /** Non-causal attention of the block over all keys at once: float32 scores and probabilities of {@code [heads, block, s]}. */
    private Tensor denseAttention(Tensor q, Tensor keySrc, Tensor valueSrc, int groups, int hd) {
        Tensor keys = o("aten::repeat_interleave.self_int", keySrc, (long) groups, 0L);
        Tensor values = o("aten::repeat_interleave.self_int", valueSrc, (long) groups, 0L);
        Tensor scores = mul(o("aten::matmul", f32(transpose(q, 0, 1)), f32(transpose(keys, 1, 2))), 1.0 / Math.sqrt(hd));
        Tensor probs = o("aten::softmax.int", scores, -1L, null);
        return bf16(o("aten::matmul", probs, f32(values)));
    }

    /**
     * The same attention over key chunks with an online softmax (float32, so the result equals the dense one up to rounding)
     * and a working set of a few hundred MB whatever the context: the dense form expands all keys and values of the global
     * layer six times in float32, 4.5 GiB each at 200k tokens, which ran the draft's GPU out of memory.
     */
    private Tensor chunkedAttention(Tensor q, Tensor keySrc, Tensor valueSrc, int groups, int hd, int s) {
        Tensor qf = f32(transpose(q, 0, 1));                                              // [heads, block, hd]
        double scale = 1.0 / Math.sqrt(hd);
        Tensor m = null, l = null, acc = null;
        for (int off = 0; off < s; off += attnChunk) {
            int len = Math.min(attnChunk, s - off);
            Tensor kc = o("aten::repeat_interleave.self_int", narrow(keySrc, 1, off, len), (long) groups, 0L);
            Tensor vc = o("aten::repeat_interleave.self_int", narrow(valueSrc, 1, off, len), (long) groups, 0L);
            Tensor sc = mul(o("aten::matmul", qf, f32(transpose(kc, 1, 2))), scale);       // [heads, block, len]
            Tensor mc = o("aten::amax", sc, new long[]{-1}, true);                          // [heads, block, 1]
            Tensor mNew = m == null ? mc : o("aten::maximum", m, mc);
            Tensor p = o("aten::exp", sub(sc, mNew));
            Tensor lc = o("aten::sum.dim_IntList", p, new long[]{-1}, true);
            Tensor pv = o("aten::matmul", p, f32(vc));                                      // [heads, block, hd]
            if (m == null) {
                l = lc;
                acc = pv;
            } else {
                Tensor a = o("aten::exp", sub(m, mNew));
                l = add(mul(l, a), lc);
                acc = add(mul(acc, a), pv);
            }
            m = mNew;
        }
        return bf16(o("aten::div.Tensor", acc, l));
    }

    /** Entries of a request's pointer row. */
    int pointerStride() {
        return 2 * c.layers() + 1;
    }

    /** {@code [N, 1, headDim / 2]} cos and sin of int32 positions on the device (graph-safe). */
    private Tensor[] ropeDevice(Tensor pos, Tensor freq) {
        Tensor angle = mul(unsqueeze(f32(pos), 1), unsqueeze(freq, 0));
        return new Tensor[]{unsqueeze(o("aten::cos", angle), 1), unsqueeze(o("aten::sin", angle), 1)};
    }

    /** Float32 inverse frequencies on the device (a constant of the graphed round). */
    Tensor frequencies() {
        return keep(Tensor.of(invFreq, invFreq.length).to(device));
    }

    /**
     * One graphed round for {@code B} requests after a verify chunk of {@code T} rows: absorbs the chunk's target features
     * (all rows; rows beyond the accepted ones are overwritten by the next block), then drafts the block of the new anchor.
     * Every shape is static and every request-dependent value is a device tensor, so the whole call can be captured.
     *
     * @param taps   bf16 {@code [B * T, 4, D]} of the verify chunk.
     * @param kept   int32 {@code [B]} rows kept per request (0 for padding requests).
     * @param p0     int32 {@code [B]} position of the chunk's first row.
     * @param anchor int64 {@code [B]} the new anchor tokens (at position {@code p0 + kept}).
     * @param ptrs   int64 {@code [B * pointerStride]} cache addresses.
     * @param rowT   int32 {@code [T]} 0..T-1.
     * @param row8   int32 {@code [block]} 0..block-1.
     * @param first  int64 {@code [B]} {@code i * T}.
     * @param freq   float32 inverse frequencies.
     * @return int64 {@code [B, block - 1]} the draft tokens.
     */
    Tensor round(int B, int T, Tensor taps, Tensor kept, Tensor p0, Tensor anchor, Tensor ptrs, Tensor rowT, Tensor row8,
                 Tensor first, Tensor freq) {
        int block = c.block(), hid = c.hidden(), heads = c.heads(), kvh = c.kvHeads(), hd = c.headDim();
        int stride = pointerStride();
        // 1. context rows of the chunk
        Tensor posAbs = reshape(add(unsqueeze(p0, 1), unsqueeze(rowT, 0)), (long) B * T);
        Tensor[] cs = ropeDevice(posAbs, freq);
        for (int i = 0; i < c.layers(); i++) {
            Tensor ctx = mix(taps, i, layer[i][DFLARE]);
            Tensor kv = linear(ctx, layer[i][KV_CTX]);
            int kvw = kvh * hd;
            Tensor k = applyRope(headNorm(reshape(narrow(kv, 1, 0, kvw), (long) B * T, kvh, hd), layer[i][KNC]), cs[0], cs[1]);
            Tensor v = contiguous(narrow(kv, 1, kvw, kvw));
            scatter(reshape(k, (long) B * T, kvw), v, ptrs, posAbs, stride, i, T, (long) B * T, ringFor(i));
        }
        // 2. the block of the new anchor
        Tensor aPos = add(p0, kept);
        Tensor end = o("aten::add.Scalar", aPos, (long) block);
        Tensor blockPos = reshape(add(unsqueeze(aPos, 1), unsqueeze(row8, 0)), (long) B * block);
        Tensor[] bs = ropeDevice(blockPos, freq);
        Tensor anchorEmbed = bf16(rms(o("aten::index_select", embed, 0L, anchor), embedNorm, args.normEps()));
        Tensor x = reshape(cat(1, unsqueeze(anchorEmbed, 1), o("aten::expand", reshape(maskEmbed, 1, 1, hid), new long[]{B, block - 1, hid})),
                (long) B * block, hid);
        Tensor[] residual = {null};
        long R = (long) B * block;
        for (int i = 0; i < c.layers(); i++) {
            Tensor[] w = layer[i];
            if (residual[0] == null) {
                residual[0] = x;
                x = rms(x, w[IN], c.eps());
            } else {
                x = fusedAddNorm(residual, x, w[IN]);
            }
            Tensor qkv = linear(x, w[QKV]);
            Tensor q = applyRope(headNorm(reshape(narrow(qkv, 1, 0, heads * hd), R, heads, hd), w[QN]), bs[0], bs[1]);
            Tensor k = applyRope(headNorm(reshape(narrow(qkv, 1, heads * hd, kvh * hd), R, kvh, hd), w[KN]), bs[0], bs[1]);
            Tensor v = contiguous(narrow(qkv, 1, (heads + kvh) * hd, kvh * hd));
            scatter(reshape(k, R, kvh * hd), v, ptrs, blockPos, stride, i, block, R, ringFor(i));
            boolean local = isLocal(i);
            int nsplit = local ? 1 : 8;
            int S = 4 * nsplit;
            int slots = heads / 3;                     // 3 query heads x 8 rows = 24 queries per slot
            Tensor pm = Tensor.empty(new Tensor.Options().dtype(smile.deep.tensor.ScalarType.Float).device(device), B, slots, S, 24);
            Tensor pl = Tensor.empty(new Tensor.Options().dtype(smile.deep.tensor.ScalarType.Float).device(device), B, slots, S, 24);
            Tensor pacc = Tensor.empty(new Tensor.Options().dtype(smile.deep.tensor.ScalarType.Float).device(device), B, slots, S, 24, 128);
            Tensor attn = Tensor.empty(new Tensor.Options().dtype(smile.deep.tensor.ScalarType.BFloat16).device(device), R, heads * hd);
            long[] ap = {ptr(q), ptr(ptrs), ptr(end), ptr(attn), ptr(pm), ptr(pl), ptr(pacc)};
            long[] aiv = {B, stride, i, local ? c.window() : 0, nsplit, heads, heads / kvh, ringFor(i)};
            smile.torch.InklingNative.op(17, ap, aiv, new double[0]);
            smile.torch.InklingNative.op(18, ap, aiv, new double[0]);
            Tensor out = linear(attn, w[O]);
            shard.allReduce(out);
            x = fusedAddNorm(residual, out, w[POST]);
            Tensor gu = linear(x, w[GATE_UP]);
            Tensor g = f32(narrow(gu, 1, 0, c.intermediate())), u = f32(narrow(gu, 1, c.intermediate(), c.intermediate()));
            x = linear(bf16(mul(mul(g, sigmoid(g)), u)), w[DOWN]);
            shard.allReduce(x);                                                      // partial sum over this rank's FFN columns
        }
        Tensor hidden = bf16(mul(finalNorm, unweightedRms(add(f32(residual[0]), f32(x)), c.eps())));      // [B * block, D]
        Tensor rows = reshape(narrow(reshape(hidden, B, block, hid), 1, 1, block - 1), (long) B * (block - 1), hid);
        int nd = block - 1;
        boolean qBase = unembed8 != null && DRAFT_FP8.contains("base");
        boolean qFold = fold8 != null;
        Tensor base = qBase ? narrow(reshape(unembed8.forward(rows), B, nd, unembed8.npad), 2, 0, vocab)
                : reshape(linear(rows, unembed), B, nd, vocab);
        // 3. the Markov head, all requests at once
        Tensor lastIdx = o("aten::clamp", add(first, sub(kept.to(smile.deep.tensor.ScalarType.Int64), o("aten::ones_like", first))), 0L, null);
        Tensor lastTap = o("aten::index_select", taps, 0L, lastIdx);                                       // [B, 4, D]
        Tensor fRnn = mix(lastTap, c.layers(), markovDflare);                                              // [B, D]
        Tensor ctxIn = f32(cat(2, reshape(rows, B, nd, hid), o("aten::expand", unsqueeze(fRnn, 1), new long[]{B, nd, hid})));
        Tensor ctx = add(o("aten::matmul", ctxIn, o("aten::t", rnnCtx)), rnnBias);                          // [B, nd, 3 rank]
        int rank = c.rank();
        Tensor state = zeros(device, smile.deep.tensor.ScalarType.BFloat16, B, rank);
        Tensor prev = anchor;
        Tensor[] out = new Tensor[nd];
        Tensor rnnT = o("aten::t", f32(rnnState));
        Tensor foldT = o("aten::t", foldWeight);
        for (int i = 0; i < nd; i++) {
            Tensor inputs = cat(1, state, o("aten::index_select", markovW1, 0L, prev));                    // [B, 2 rank]
            Tensor raw = add(reshape(narrow(ctx, 1, i, 1), B, 3L * rank), o("aten::matmul", f32(inputs), rnnT));
            Tensor r = bf16(raw);
            Tensor gate = bf16(sigmoid(f32(narrow(r, 1, 0, rank))));
            Tensor cand = bf16(tanh(f32(narrow(r, 1, rank, rank))));
            Tensor keepPart = bf16(mul(f32(gate), f32(state)));
            Tensor update = bf16(mul(f32(bf16(o("aten::rsub.Scalar", f32(gate), 1.0))), f32(cand)));
            Tensor latent = bf16(tanh(f32(narrow(r, 1, 2L * rank, rank))));
            state = bf16(add(f32(keepPart), f32(update)));
            Tensor bias = qFold ? add(narrow(fold8.forward(latent), 1, 0, vocab), unsqueeze(foldBias, 0))
                    : o("aten::addmm", unsqueeze(foldBias, 0), latent, foldT);
            Tensor sum = bf16(add(f32(reshape(narrow(base, 1, i, 1), B, vocab)), f32(bias)));
            Tensor capped = o("aten::mul.Scalar", o("aten::tanh", o("aten::div.Scalar", sum, args.finalLogitSoftcap())),
                    args.finalLogitSoftcap());
            prev = o("aten::argmax", capped, -1L, false);
            out[i] = unsqueeze(prev, 1);
        }
        return cat(1, out);
    }

    private static long ptr(Tensor t) {
        return smile.torch.InklingNative.dataPtr(t);
    }

    private void scatter(Tensor k, Tensor v, Tensor ptrs, Tensor pos, int stride, int layer, int rowsPer, long rows, int ring) {
        smile.torch.InklingNative.op(16, new long[]{ptr(k), ptr(v), ptr(ptrs), ptr(pos)},
                new long[]{rows, stride, layer, rowsPer, ring, c.kvHeads()}, new double[0]);
    }
}
