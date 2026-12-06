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

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.BiConsumer;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.util.AutoScope;
import static smile.llm.model.qwen4.Qx.*;

/**
 * Qwen4-35B-A3B on one GPU: 40 layers (Gated DeltaNet or sparse full attention) with hyper-connections, an n-gram embedding
 * layer after the first layer's stream is formed, and a MoE with fp8 experts in every layer.
 */
public final class Qwen4Model implements AutoCloseable {
    private final Qwen4ModelArgs args;
    private final DeepSeekCheckpoint ck;
    private final Tensor embed;
    private final Tensor lmHead;
    private final Qwen4Hc[] attnHc;
    private final Qwen4Hc[] mlpHc;
    private final Qwen4Hc mixer;
    private final Qwen4Gdn[] gdn;
    private final Qwen4Attention[] attention;
    private final Qwen4Moe[] moe;
    private final Qwen4Ple ple;
    private final Qwen4Vision vision;
    /** Receives named intermediate activations (tests); may be {@code null}. */
    public volatile BiConsumer<String, Tensor> tap;

    /** The state of one request. */
    public static final class Session {
        private final Object[] layers;
        private final Qwen4Ple.State ple;
        private int position;
        private int capacity;
        private float[][] rope;
        private int ropeDelta;
        private Decode decode;
        private int decodeSteps;
        private int epoch;                 // grows with every growth of the caches (their addresses change)

        private Session(Object[] layers, Qwen4Ple.State ple) {
            this.layers = layers;
            this.ple = ple;
        }

        /**
         * The number of tokens processed.
         *
         * @return the position of the next token.
         */
        public int position() {
            return position;
        }

        /** Frees the caches and states. */
        public void close() {
            for (Object o : layers) {
                if (o instanceof Qwen4Attention.State a) {
                    a.close();
                } else if (o instanceof Qwen4Gdn.State g) {
                    g.close();
                }
            }
            if (ple != null) {
                ple.close();
            }
            if (decode != null) {
                decode.close();
            }
        }
    }

    /** The fixed-address inputs of the decode step and, once captured, its CUDA graph. */
    private static final class Decode {
        final Tensor ids;
        final Tensor posF;
        final Tensor posL;
        final Tensor ropeF;
        final Tensor rows;
        Tensor logits;
        java.lang.foreign.MemorySegment graph;

        Decode(int pleRows, int rowWidth) {
            this.ids = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Int64).device(device()), 1));
            this.posF = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float).device(device()), 1));
            this.posL = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Int64).device(device()), 1));
            this.ropeF = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float).device(device()), 1));
            this.rows = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.UInt8).device(device()), pleRows, rowWidth));
        }

        void close() {
            if (graph != null) {
                smile.torch.Native.cudaGraphDestroy(graph);
                graph = null;
            }
            ids.close();
            posF.close();
            posL.close();
            ropeF.close();
            rows.close();
            if (logits != null) {
                logits.close();
            }
        }
    }

    private Qwen4Model(Qwen4ModelArgs args, DeepSeekCheckpoint ck, String dir) {
        this.args = args;
        this.ck = ck;
        int n = args.numLayers();
        this.embed = Qx.load(ck, "model.language_model.embed_tokens.weight");
        this.lmHead = Qx.load(ck, "lm_head.weight");
        this.attnHc = new Qwen4Hc[n];
        this.mlpHc = new Qwen4Hc[n];
        this.gdn = new Qwen4Gdn[n];
        this.attention = new Qwen4Attention[n];
        this.moe = new Qwen4Moe[n];
        for (int i = 0; i < n; i++) {
            String p = args.layerPrefix(i);
            attnHc[i] = new Qwen4Hc(ck, p + "attn_hyper_connection.", args, true);
            mlpHc[i] = new Qwen4Hc(ck, p + "mlp_hyper_connection.", args, true);
            if (args.fullAttention()[i]) {
                attention[i] = new Qwen4Attention(ck, p, args);
            } else {
                gdn[i] = new Qwen4Gdn(ck, p, args);
            }
            moe[i] = new Qwen4Moe(ck, p + "mlp.", args);
        }
        this.mixer = new Qwen4Hc(ck, "model.language_model.hyper_connection_mixer.", args, false);
        this.ple = args.pleLayer() < n ? new Qwen4Ple(ck, args) : null;
        Qwen4Vision v = null;
        if (!"0".equals(System.getenv("SMILE_QWEN4_VISION")) && dir != null) {
            try {
                v = Qwen4Vision.load(dir, ck, null);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        this.vision = v;
    }

    Qwen4Vision vision() {
        return vision;
    }

    /**
     * Loads the model.
     *
     * @param checkpointDir the checkpoint.
     * @param layers        layers to load (0 = all).
     * @param device        the CUDA device index.
     * @return the model.
     * @throws IOException if the checkpoint cannot be read.
     */
    public static Qwen4Model load(String checkpointDir, int layers, byte device) throws IOException {
        Qx.setDevice(Device.CUDA(device));
        Qwen4ModelArgs args = Qwen4ModelArgs.load(Path.of(checkpointDir, "config.json").toFile());
        if (layers > 0 && layers < args.numLayers()) {
            args = args.slice(layers);
        }
        return new Qwen4Model(args, new DeepSeekCheckpoint(Path.of(checkpointDir)), checkpointDir);
    }

    /**
     * The hyperparameters.
     *
     * @return the arguments.
     */
    public Qwen4ModelArgs args() {
        return args;
    }

    /**
     * Creates the state of a request.
     *
     * @param capacity the most positions it will hold.
     * @return the session.
     */
    public Session newSession(int capacity) {
        capacity = Math.max(1024, capacity);
        Object[] layers = new Object[args.numLayers()];
        for (int i = 0; i < layers.length; i++) {
            layers[i] = args.fullAttention()[i] ? attention[i].newState(capacity) : gdn[i].newState();
        }
        Session s = new Session(layers, ple == null ? null : ple.newState());
        s.capacity = capacity;
        return s;
    }

    /** The state of a request after {@code position} tokens (device copies; freed by {@link #close}). */
    public static final class Snapshot {
        private final int position;
        private final Object[] layers;        // per layer: Tensor[] copies
        private final long[] previous;
        private final Tensor pleConv;
        private final long bytes;

        private Snapshot(int position, Object[] layers, long[] previous, Tensor pleConv, long bytes) {
            this.position = position;
            this.layers = layers;
            this.previous = previous;
            this.pleConv = pleConv;
            this.bytes = bytes;
        }

        /** @return the number of tokens the state covers. */
        public int position() {
            return position;
        }

        /** @return the device memory of the copies. */
        public long bytes() {
            return bytes;
        }

        /** Frees the copies. */
        public void close() {
            for (Object o : layers) {
                for (Tensor t : (Tensor[]) o) {
                    t.close();
                }
            }
            pleConv.close();
        }
    }

    private static long bytesOf(Tensor t) {
        long n = 1;
        for (long d : t.shape()) {
            n *= d;
        }
        return n * (t.dtype() == ScalarType.Float || t.dtype() == ScalarType.Int32 ? 4 : t.dtype() == ScalarType.Int64 ? 8
                : t.dtype() == ScalarType.UInt8 ? 1 : 2);
    }

    private static Tensor copyOf(Tensor t) {
        return keep(o("aten::clone", t));
    }

    /**
     * Copies the state of a request.
     *
     * @param s the request, {@code s.position()} tokens in.
     * @return the snapshot.
     */
    public Snapshot snapshot(Session s) {
        int pos = s.position;
        int blocks = pos / args.indexRatio();
        Object[] layers = new Object[s.layers.length];
        long bytes = 0;
        for (int i = 0; i < layers.length; i++) {
            Tensor[] t;
            if (s.layers[i] instanceof Qwen4Attention.State a) {
                t = new Tensor[]{copyOf(narrow(a.k, 1, 0, pos)), copyOf(narrow(a.v, 1, 0, pos)),
                        copyOf(narrow(a.raw, 0, 0, pos)), copyOf(narrow(a.compressed, 0, 0, blocks))};
            } else {
                Qwen4Gdn.State g = (Qwen4Gdn.State) s.layers[i];
                t = new Tensor[]{copyOf(g.conv), copyOf(g.recurrent)};
            }
            for (Tensor x : t) {
                bytes += bytesOf(x);
            }
            layers[i] = t;
        }
        Tensor conv = copyOf(s.ple.conv);
        bytes += bytesOf(conv);
        return new Snapshot(pos, layers, s.ple.previous.clone(), conv, bytes);
    }

    /**
     * Sets a fresh request to the state of a snapshot.
     *
     * @param snap the snapshot.
     * @param s    a request at position 0.
     */
    public void restore(Snapshot snap, Session s) {
        if (s.position != 0) {
            throw new IllegalStateException("restore needs a request at position 0");
        }
        ensureCapacity(s, snap.position + 1);
        for (int i = 0; i < s.layers.length; i++) {
            Tensor[] t = (Tensor[]) snap.layers[i];
            if (s.layers[i] instanceof Qwen4Attention.State a) {
                smile.torch.Native.copy_(narrow(a.k, 1, 0, t[0].size(1)), t[0]);
                smile.torch.Native.copy_(narrow(a.v, 1, 0, t[1].size(1)), t[1]);
                smile.torch.Native.copy_(narrow(a.raw, 0, 0, t[2].size(0)), t[2]);
                if (t[3].size(0) > 0) {
                    smile.torch.Native.copy_(narrow(a.compressed, 0, 0, t[3].size(0)), t[3]);
                }
            } else {
                Qwen4Gdn.State g = (Qwen4Gdn.State) s.layers[i];
                smile.torch.Native.copy_(g.conv, t[0]);
                smile.torch.Native.copy_(g.recurrent, t[1]);
            }
        }
        smile.torch.Native.copy_(s.ple.conv, snap.pleConv);
        System.arraycopy(snap.previous, 0, s.ple.previous, 0, snap.previous.length);
        s.position = snap.position;
    }

    /** Grows the attention caches of a request when {@code needed} positions do not fit (a CUDA graph is captured again). */
    private void ensureCapacity(Session s, int needed) {
        int capacity = s.capacity;
        if (needed <= capacity) {
            return;
        }
        int bigger = (int) Math.min(args.maxSeqLen() + 8L, Math.max((long) needed + 1024, capacity * 2L));
        bigger = (bigger + 1023) / 1024 * 1024;
        for (int i = 0; i < s.layers.length; i++) {
            if (s.layers[i] instanceof Qwen4Attention.State a) {
                attention[i].grow(a, bigger);
            }
        }
        s.capacity = bigger;
        s.epoch++;
        if (s.decode != null && s.decode.graph != null) {
            smile.torch.Native.cudaGraphDestroy(s.decode.graph);
            s.decode.graph = null;
        }
    }

    private static final boolean PROF = System.getenv("SMILE_QWEN4_PROF") != null;
    private static final java.util.Map<String, Long> TIMES = new java.util.TreeMap<>();
    private static long mark;

    /** With {@code SMILE_QWEN4_PROF} set: waits for the device and adds the time since the last call to {@code name}. */
    private static void prof(String name, Tensor t) {
        if (!PROF) {
            return;
        }
        if (t != null) {
            o("aten::sum", t.dim() == 0 ? t : reshape(f32(t), -1L)).doubleValue();
        }
        long now = System.nanoTime();
        if (name != null) {
            TIMES.merge(name, now - mark, Long::sum);
        }
        mark = now;
    }

    /** The times collected with {@code SMILE_QWEN4_PROF}, in milliseconds. */
    public static String profile() {
        StringBuilder sb = new StringBuilder();
        TIMES.forEach((k, v) -> sb.append(String.format("%s %.0f ms  ", k, v / 1e6)));
        return sb.toString();
    }

    private void tap(String name, Tensor t) {
        BiConsumer<String, Tensor> sink = tap;
        if (sink != null) {
            sink.accept(name, t);
        }
    }

    /**
     * Runs a chunk of tokens (a prefill chunk or one decode token).
     *
     * @param s   the request state.
     * @param ids the tokens.
     * @return the logits of the last token, {@code [vocab]} float32.
     */
    public Tensor forward(Session s, int[] ids) {
        return forward(s, ids, false);
    }

    /**
     * Runs a chunk of tokens.
     *
     * @param s    the request state.
     * @param ids  the tokens.
     * @param all  whether to return the logits of every token ({@code [T, vocab]}) instead of the last one.
     * @return the logits, float32.
     */
    public Tensor forward(Session s, int[] ids, boolean all) {
        return forward(s, ids, all, null, null);
    }

    /**
     * Gives a request the rotary positions of its prompt (a prompt with images).
     *
     * @param s     the request.
     * @param rope  {@code [3][length]} positions (time, height, width) of the prompt tokens.
     * @param delta the offset of the positions of the tokens after the prompt.
     */
    public void setRope(Session s, float[][] rope, int delta) {
        s.rope = rope;
        s.ropeDelta = delta;
    }

    /**
     * Runs a chunk of a prompt with images: the embeddings of the placeholder rows are replaced by the vision features.
     *
     * @param s       the request.
     * @param ids     the tokens of the chunk.
     * @param rows    the rows of the chunk that are image placeholders.
     * @param feature the vision features of those rows {@code [rows.length, dim]} (bfloat16), or {@code null}.
     * @return the logits of the last token.
     */
    public Tensor forward(Session s, int[] ids, int[] rows, Tensor feature) {
        return forward(s, ids, false, rows, feature);
    }

    private Tensor forward(Session s, int[] ids, boolean all, int[] padRows, Tensor features) {
        if (padRows == null && !all && ids.length == 1 && s.position > 0 && tap == null && DECODE_FIXED) {
            return decode(s, ids[0]);
        }
        ensureCapacity(s, s.position + ids.length);
        long[] idl = new long[ids.length];
        for (int i = 0; i < ids.length; i++) {
            idl[i] = ids[i];
        }
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor emb = o("aten::embedding", embed, Tensor.of(idl).to(device()));
            if (padRows != null && padRows.length > 0) {
                long[] rl = new long[padRows.length];
                for (int i = 0; i < rl.length; i++) {
                    rl[i] = padRows[i];
                }
                emb = o("aten::index_copy", emb, 0L, Tensor.of(rl).to(device()), features);
            }
            tap("embed", emb);
            Tensor x = cat(1, emb, emb, emb, emb);
            for (int l = 0; l < args.numLayers(); l++) {
                AutoScope layerScope = new AutoScope();
                Tensor.push(layerScope);
                try {
                    if (l == args.pleLayer() && ple != null) {
                        x = ple.forward(x, ids, s.ple);
                        tap("ple" + l, x);
                    }
                    prof(null, null);
                    Qwen4Hc.Mixed m = attnHc[l].mix(x);
                    tap("attnin" + l, m.block());
                    prof("hc", m.block());
                    Tensor a = args.fullAttention()[l]
                            ? attention[l].forward(m.block(), (Qwen4Attention.State) s.layers[l], s.position, s.rope)
                            : gdn[l].forward(m.block(), (Qwen4Gdn.State) s.layers[l]);
                    tap("attn" + l, a);
                    prof(args.fullAttention()[l] ? "attention" : "gdn", a);
                    x = attnHc[l].combine(x, a, m.normed());
                    tap("layer" + l + ".0", x);
                    Qwen4Hc.Mixed m2 = mlpHc[l].mix(x);
                    tap("mlpin" + l, m2.block());
                    prof("hc", m2.block());
                    Tensor mo = moe[l].forward(m2.block());
                    tap("mlp" + l, mo);
                    prof("moe", mo);
                    x = mlpHc[l].combine(x, mo, m2.normed());
                    x.promoteToParent();
                } finally {
                    Tensor.pop();
                }
            }
            Tensor fin = mixer.mix(x).block();
            tap("final", fin);
            Tensor last = all ? fin : narrow(fin, 0, fin.size(0) - 1, 1);
            Tensor logits = f32(linear(last, lmHead));
            if (!all) {
                logits = reshape(logits, (long) args.vocabSize());
            }
            logits.promoteToParent();
            s.position += ids.length;
            return logits;
        } finally {
            Tensor.pop();
        }
    }

    /** The sparse attention layer {@code l} (tests). */
    Qwen4Attention attentionLayer(int l) {
        return attention[l];
    }

    /** The DeltaNet layer {@code l} (tests). */
    Qwen4Gdn gdnLayer(int l) {
        return gdn[l];
    }

    /** The state of layer {@code l} of a request (tests). */
    Object layerState(Session s, int l) {
        return s.layers[l];
    }

    /** {@code SMILE_QWEN4_GRAPH=0} keeps the decode step eager (it still uses the fixed-shape operators). */
    /** Whether decode steps from the second token on replay a CUDA graph. */
    public static volatile boolean graphs = !"0".equals(System.getenv("SMILE_QWEN4_GRAPH"));
    private static final boolean DECODE_FIXED = !"0".equals(System.getenv("SMILE_QWEN4_FIXED_DECODE"));

    private static void set(Tensor dst, Tensor src) {
        smile.torch.Native.copy_(dst, src);
    }

    /** Writes the inputs of one decode token into the fixed buffers (and grows the caches when needed). */
    private Decode prepareDecode(Session s, int token) {
        if (s.decode == null) {
            s.decode = new Decode(args.headsPerNgram() * (args.ngramSize() - 1), 128);
        }
        ensureCapacity(s, s.position + 1);
        for (int i = 0; i < s.layers.length; i++) {
            if (s.layers[i] instanceof Qwen4Attention.State a) {
                attention[i].ensureConstants(a);
            }
        }
        Decode d = s.decode;
        int pos = s.position;
        if (ple != null) {
            Tensor rows = ple.rows(new int[]{token}, s.ple);
            set(d.rows, rows);
            rows.close();
        }
        set(d.ids, Tensor.of(new long[]{token}).to(device()));
        set(d.posF, Tensor.of(new float[]{pos}).to(device()));
        set(d.posL, Tensor.of(new long[]{pos}).to(device()));
        set(d.ropeF, Tensor.of(new float[]{pos + s.ropeDelta}).to(device()));
        return d;
    }

    /** The decode step after {@link #prepareDecode}: a CUDA graph from the second token on, eager before. */
    private Tensor runDecode(Session s, Decode d) {
        Tensor result;
        if (graphs && s.decodeSteps >= 1) {
            if (d.graph == null) {
                capture(s, d);
            }
            smile.torch.Native.cudaGraphReplay(d.graph);
            result = o("aten::clone", d.logits);
        } else {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try (var guard = Tensor.noGradGuard()) {
                result = decodeBody(s, d);
                result.promoteToParent();
            } finally {
                Tensor.pop();
            }
        }
        s.decodeSteps++;
        s.position++;
        return result;
    }

    /** One decode token (fixed shapes; a CUDA graph from the second token on). */
    private Tensor decode(Session s, int token) {
        return runDecode(s, prepareDecode(s, token));
    }

    /** {@code SMILE_QWEN4_OVERLAP=0} runs the decode steps of several requests one after the other. */
    private static final boolean OVERLAP = !"0".equals(System.getenv("SMILE_QWEN4_OVERLAP"));

    /** {@code SMILE_QWEN4_BATCH=0} never batches the decode steps of several requests into one graph. */
    private static final boolean BATCHING = !"0".equals(System.getenv("SMILE_QWEN4_BATCH"));

    /** The decode step of a fixed set of requests as one CUDA graph (the requests' caches are read at fixed addresses). */
    private static final class BatchDecode {
        final Session[] members;
        final int[] epochs;
        final Tensor ids;
        final Tensor posF;
        final Tensor posL;
        final Tensor ropeF;
        final Tensor rows;
        final int pleRows;
        Tensor logits;
        java.lang.foreign.MemorySegment graph;
        boolean warm;                       // one eager step ran

        BatchDecode(Session[] members, int pleRows) {
            this.members = members;
            this.pleRows = pleRows;
            this.epochs = new int[members.length];
            for (int i = 0; i < members.length; i++) {
                epochs[i] = members[i].epoch;
            }
            int b = members.length;
            this.ids = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Int64).device(device()), b));
            this.posF = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float).device(device()), b));
            this.posL = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Int64).device(device()), b));
            this.ropeF = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float).device(device()), b));
            this.rows = keep(Tensor.zeros(new Tensor.Options().dtype(ScalarType.UInt8).device(device()), (long) b * pleRows, 128));
        }

        boolean matches(Session[] ss) {
            if (ss.length != members.length) {
                return false;
            }
            for (int i = 0; i < ss.length; i++) {
                if (ss[i] != members[i] || ss[i].epoch != epochs[i]) {
                    return false;
                }
            }
            return true;
        }

        void close() {
            if (graph != null) {
                smile.torch.Native.cudaGraphDestroy(graph);
                graph = null;
            }
            ids.close();
            posF.close();
            posL.close();
            ropeF.close();
            rows.close();
            if (logits != null) {
                logits.close();
            }
        }
    }

    private BatchDecode batch;

    private Tensor[] decodeGroup(Session[] ss, int[] tokens) {
        int b = ss.length;
        for (Session s : ss) {
            ensureCapacity(s, s.position + 1);
            for (int i = 0; i < s.layers.length; i++) {
                if (s.layers[i] instanceof Qwen4Attention.State a) {
                    attention[i].ensureConstants(a);
                }
            }
        }
        if (batch == null || !batch.matches(ss)) {
            if (batch != null) {
                batch.close();
            }
            batch = new BatchDecode(ss.clone(), args.headsPerNgram() * (args.ngramSize() - 1));
        }
        BatchDecode d = batch;
        long[] idl = new long[b];
        float[] pf = new float[b];
        long[] pl = new long[b];
        float[] rf = new float[b];
        for (int i = 0; i < b; i++) {
            idl[i] = tokens[i];
            pf[i] = ss[i].position;
            pl[i] = ss[i].position;
            rf[i] = ss[i].position + ss[i].ropeDelta;
            if (ple != null) {
                Tensor rows = ple.rows(new int[]{tokens[i]}, ss[i].ple);
                set(narrow(d.rows, 0, (long) i * d.pleRows, d.pleRows), rows);
                rows.close();
            }
        }
        set(d.ids, Tensor.of(idl).to(device()));
        set(d.posF, Tensor.of(pf).to(device()));
        set(d.posL, Tensor.of(pl).to(device()));
        set(d.ropeF, Tensor.of(rf).to(device()));
        Tensor logits;
        if (!d.warm) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try (var guard = Tensor.noGradGuard()) {
                logits = decodeBodyBatch(ss, d);
                logits.promoteToParent();
            } finally {
                Tensor.pop();
            }
            d.warm = true;
        } else {
            if (d.graph == null) {
                d.graph = smile.torch.Native.cudaGraphCreate();
                smile.torch.Native.cudaGraphCaptureBegin(d.graph, device().index());
                Tensor out;
                AutoScope scope = new AutoScope();
                Tensor.push(scope);
                try (var guard = Tensor.noGradGuard()) {
                    out = decodeBodyBatch(ss, d);
                    out.promoteToParent();
                } finally {
                    smile.torch.Native.cudaGraphCaptureEnd(d.graph);
                    Tensor.pop();
                }
                d.logits = keep(out);
            }
            smile.torch.Native.cudaGraphReplay(d.graph);
            logits = o("aten::clone", d.logits);
        }
        Tensor[] out = new Tensor[b];
        for (int i = 0; i < b; i++) {
            out[i] = o("aten::clone", o("aten::select.int", logits, 0L, (long) i));
            ss[i].decodeSteps++;
            ss[i].position++;
        }
        logits.close();
        return out;
    }

    /** The decode token of B requests as device operators on the fixed input buffers of the batch. */
    private Tensor decodeBodyBatch(Session[] ss, BatchDecode d) {
        int b = ss.length;
        Tensor emb = o("aten::embedding", embed, d.ids);                                        // [B, dim]
        Tensor x = cat(1, emb, emb, emb, emb);
        for (int l = 0; l < args.numLayers(); l++) {
            if (l == args.pleLayer() && ple != null) {
                Tensor[] parts = new Tensor[b];
                for (int i = 0; i < b; i++) {
                    parts[i] = ple.apply(narrow(x, 0, i, 1), narrow(d.rows, 0, (long) i * d.pleRows, d.pleRows), 1, ss[i].ple);
                }
                x = cat(0, parts);
            }
            Qwen4Hc.Mixed m = attnHc[l].mix(x);
            Tensor a;
            if (args.fullAttention()[l]) {
                Tensor[] parts = new Tensor[b];
                for (int i = 0; i < b; i++) {
                    parts[i] = attention[l].decode(narrow(m.block(), 0, i, 1), (Qwen4Attention.State) ss[i].layers[l],
                            narrow(d.posF, 0, i, 1), narrow(d.posL, 0, i, 1), narrow(d.ropeF, 0, i, 1));
                }
                a = cat(0, parts);
            } else {
                Qwen4Gdn.State[] sts = new Qwen4Gdn.State[b];
                for (int i = 0; i < b; i++) {
                    sts[i] = (Qwen4Gdn.State) ss[i].layers[l];
                }
                a = gdn[l].decodeBatch(m.block(), sts);
                if (a == null) {
                    throw new IllegalStateException("the batched DeltaNet decode is not available");
                }
            }
            x = attnHc[l].combine(x, a, m.normed());
            Qwen4Hc.Mixed m2 = mlpHc[l].mix(x);
            x = mlpHc[l].combine(x, moe[l].forward(m2.block()), m2.normed());
        }
        Tensor fin = mixer.mix(x).block();
        return o("aten::contiguous", f32(linear(fin, lmHead)));                                // [B, vocab]
    }

    /**
     * One decode token of several requests. Requests that decoded before form one batch (one CUDA graph over all their
     * rows, built for this set of requests and reused while it stays the same); a request with a captured graph of its own
     * launches it without waiting, so it overlaps with the batch; the others run one after the other.
     *
     * @param ss     the requests (all at a position above 0).
     * @param tokens the token of each request.
     * @return the logits of each request, {@code [vocab]} float32.
     */
    public Tensor[] decodeBatch(Session[] ss, int[] tokens) {
        Tensor[] out = new Tensor[ss.length];
        boolean[] launched = new boolean[ss.length];
        boolean async = OVERLAP && graphs && ss.length > 1 && smile.torch.Native.cudaGraphAsyncAvailable() && tap == null && DECODE_FIXED;
        java.util.List<Integer> group = new java.util.ArrayList<>();
        if (async && BATCHING) {
            for (int i = 0; i < ss.length; i++) {
                if (ss[i].decodeSteps >= 1) {
                    group.add(i);
                }
            }
            if (group.size() < 2) {
                group.clear();
            }
        }
        for (int i = 0; i < ss.length; i++) {
            Session s = ss[i];
            if (group.contains(i)) {
                continue;
            }
            if (!async) {
                out[i] = forward(s, new int[]{tokens[i]});
                continue;
            }
            Decode d = prepareDecode(s, tokens[i]);
            if (s.decodeSteps >= 1 && d.graph != null) {
                smile.torch.Native.cudaGraphReplayAsync(d.graph);
                launched[i] = true;
            } else {
                out[i] = runDecode(s, d);
            }
        }
        if (!group.isEmpty()) {
            Session[] gs = new Session[group.size()];
            int[] gt = new int[group.size()];
            for (int k = 0; k < gs.length; k++) {
                gs[k] = ss[group.get(k)];
                gt[k] = tokens[group.get(k)];
            }
            Tensor[] rows = decodeGroup(gs, gt);
            for (int k = 0; k < gs.length; k++) {
                out[group.get(k)] = rows[k];
            }
        }
        for (int i = 0; i < ss.length; i++) {
            if (launched[i]) {
                Session s = ss[i];
                smile.torch.Native.cudaGraphWait(s.decode.graph);
                out[i] = o("aten::clone", s.decode.logits);
                s.decodeSteps++;
                s.position++;
            }
        }
        return out;
    }

    private void capture(Session s, Decode d) {
        d.graph = smile.torch.Native.cudaGraphCreate();
        smile.torch.Native.cudaGraphCaptureBegin(d.graph, device().index());
        Tensor out;
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try (var guard = Tensor.noGradGuard()) {
            out = decodeBody(s, d);
            out.promoteToParent();
        } finally {
            smile.torch.Native.cudaGraphCaptureEnd(d.graph);
            Tensor.pop();
        }
        d.logits = keep(out);
    }

    /** The decode token as device operators on the fixed input buffers. */
    private Tensor decodeBody(Session s, Decode d) {
        Tensor emb = o("aten::embedding", embed, d.ids);
        Tensor x = cat(1, emb, emb, emb, emb);
        for (int l = 0; l < args.numLayers(); l++) {
            if (l == args.pleLayer() && ple != null) {
                x = ple.apply(x, d.rows, 1, s.ple);
            }
            Qwen4Hc.Mixed m = attnHc[l].mix(x);
            Tensor a = args.fullAttention()[l]
                    ? attention[l].decode(m.block(), (Qwen4Attention.State) s.layers[l], d.posF, d.posL, d.ropeF)
                    : gdn[l].forward(m.block(), (Qwen4Gdn.State) s.layers[l]);
            x = attnHc[l].combine(x, a, m.normed());
            Qwen4Hc.Mixed m2 = mlpHc[l].mix(x);
            x = mlpHc[l].combine(x, moe[l].forward(m2.block()), m2.normed());
        }
        Tensor fin = mixer.mix(x).block();
        return reshape(f32(linear(fin, lmHead)), (long) args.vocabSize());
    }

    @Override
    public void close() {
        try {
            ck.close();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
