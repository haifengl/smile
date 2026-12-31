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

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.llm.parallel.TensorParallelGroup;

import static smile.llm.model.mistral.Mx.*;

/**
 * The Mistral 5 text model: the blocks spread over the given devices, or one rank of a tensor- and expert-parallel
 * group. It follows Mistral's implementation operation by operation and is the yardstick for the fused kernels.
 *
 * @author Haifeng Li
 */
public final class Mistral5Model implements AutoCloseable {
    /**
     * A residual connection: per stream, the factor of the read, and the gain and decay of the write, worked out from
     * the logits at load.
     */
    private record Connection(Tensor factor, Tensor gain, Tensor decay) {
        static Connection of(DeepSeekCheckpoint ck, String prefix, Mistral5ModelArgs args, Device device) {
            return new Connection(factor(ck, prefix + ".reader.read_logit", device),
                    scoped(() -> mul(sigmoid(f32(load(ck, prefix + ".writer.write_logit", device))), 2.0)),
                    scoped(() -> add(mul(sigmoid(mul(f32(load(ck, prefix + ".writer.discount.retention_logit", device)),
                            -1.0)), -args.maxForget()), 1.0)));
        }

        static Tensor factor(DeepSeekCheckpoint ck, String name, Device device) {
            return scoped(() -> f32(bf16(sigmoid(f32(load(ck, name, device))))));
        }
    }

    private final class Block {
        final Mistral5ModelArgs.Block spec;
        final Device device;
        final Tensor attentionNorm, ffnNorm, shortcutNorm, shortcutRead, w1, w2;
        final Connection attention, ffn;
        final Mistral5Gdp gdp;
        final Mistral5Dsa dsa;
        final Mistral5Moe moe;

        Block(Mistral5ModelArgs.Block spec, Device device) {
            this.spec = spec;
            this.device = device;
            String p = "layers." + spec.mixerIndex();
            String f = "layers." + spec.ffnIndex();
            attentionNorm = weight(ck, p + ".attention_norm.weight", device);
            attention = Connection.of(ck, p + ".attention_connection", args, device);
            boolean linear = spec.mixer() == Mistral5ModelArgs.Mixer.GDP;
            gdp = linear ? new Mistral5Gdp(ck, p, args, device, par) : null;
            dsa = linear ? null : new Mistral5Dsa(ck, p, args, device, par);
            boolean any = spec.ffn() != Mistral5ModelArgs.FeedForward.NONE;
            ffnNorm = any ? weight(ck, f + ".ffn_norm.weight", device) : null;
            ffn = any ? Connection.of(ck, f + ".ffn_connection", args, device) : null;
            boolean experts = spec.ffn() == Mistral5ModelArgs.FeedForward.MOE;
            moe = experts ? new Mistral5Moe(ck, p, args, device, par) : null;
            shortcutNorm = experts ? weight(ck, p + ".shortcut_moe_pre_norm.weight", device) : null;
            shortcutRead = experts ? Connection.factor(ck, p + ".shortcut_moe_reader.read_logit", device) : null;
            boolean dense = spec.ffn() == Mistral5ModelArgs.FeedForward.DENSE;
            w1 = dense ? par.shard(ck, f + ".ffn.ffn.w1.weight", 0, device) : null;
            w2 = dense ? par.shard(ck, f + ".ffn.ffn.w2.weight", 1, device) : null;
        }

        /**
         * {@code streams} hold positions of one sequence, or one position of each of several; {@code at} is
         * {@code null}, or the positions of the tokens of a capturable decode step.
         */
        Tensor forward(Tensor streams, Session[] batch, int layer, Tensor at) {
            // the routed experts read the streams the block received, not the ones the mixer has written to
            stage(null, streams);
            Tensor shortcut = moe != null ? read(streams, shortcutRead, shortcutNorm) : null;
            Tensor x = read(streams, attention.factor(), attentionNorm);
            stage("residual.read", x);
            Tensor y;
            if (gdp != null) {
                Mistral5Gdp.State[] states = new Mistral5Gdp.State[batch.length];
                Arrays.setAll(states, b -> (Mistral5Gdp.State) batch[b].states[layer]);
                y = gdp.forward(x, states);
            } else {
                Mistral5Dsa.State[] states = new Mistral5Dsa.State[batch.length];
                Arrays.setAll(states, b -> (Mistral5Dsa.State) batch[b].states[layer]);
                y = dsa.forward(x, states, at);
            }
            stage(gdp != null ? "gdp" : "dsa", y);
            streams = write(streams, y, attention);
            stage("residual.write", streams);
            if (ffn != null) {
                Tensor h = read(streams, ffn.factor(), ffnNorm);
                stage("residual.read", h);
                Tensor update;
                if (moe != null) {
                    Tensor shared = moe.shared(h);
                    stage("shared", shared);
                    Tensor routed = moe.routed(shortcut);
                    stage("routed", routed);
                    update = add(f32(shared), f32(routed));
                } else {
                    update = par.columnLinear(activation(linear(h, w1), args.activationClamp()), w2);
                    stage("dense", update);
                }
                streams = write(streams, update, ffn);
                stage("residual.write", streams);
            }
            return streams;
        }
    }

    /** The state of one sequence. */
    public final class Session implements AutoCloseable {
        private final AutoCloseable[] states;
        /** The order of creation, the same on every rank: a batch takes its sessions in this order. */
        private final int serial;
        private long length;
        private long capacity;
        /** The draft cache; {@code null} without a drafter. */
        private final Mistral5Dsa.State draft = drafter == null ? null : new Mistral5Dsa.State();
        /**
         * {@code [WINDOW, dim]}: the hidden states of the positions whose draft entries are not written yet. The next
         * round of drafts writes them, with the tokens in {@code unwritten} and the next token.
         */
        private Tensor window;
        /** The tokens at the positions of {@code window}'s rows but the first; {@code null} if drafting is off. */
        private int[] unwritten;
        /** The state a later request with the same first tokens can start from; {@code null} if there is none. */
        private Snapshot snapshot;
        /** The graph of a verify of a full window, and those of a round of drafts by the number of unwritten rows. */
        private Captured verifyGraph;
        private final Captured[] draftGraphs = new Captured[Mistral5.DRAFTS + 2];
        /** The graphs that take back the end of a window, by the number of positions kept. */
        private final Mistral5Graph[] rewindGraphs = new Mistral5Graph[Mistral5.DRAFTS + 1];

        private Session(AutoCloseable[] states, int serial) {
            this.states = states;
            this.serial = serial;
        }

        /**
         * Tokens processed so far.
         *
         * @return the position of the next token.
         */
        public long length() {
            return length;
        }

        /** Returns the session to the model, which reuses its buffers and decode graph for a later sequence. */
        @Override
        public void close() {
            for (AutoCloseable s : states) {
                if (s instanceof Mistral5Gdp.State gdp) {
                    gdp.reset();
                } else {
                    ((Mistral5Dsa.State) s).reset();
                }
            }
            length = 0;
            if (draft != null) {
                draft.reset();
            }
            unwritten = null;
            idle.add(this);
        }

        private void dropSnapshot() {
            if (snapshot != null) {
                snapshot.close();
                snapshot = null;
            }
        }

        private void free() {
            dropSnapshot();
            graphs.entrySet().removeIf(e -> {
                boolean mine = e.getKey().contains(this);
                if (mine) {
                    e.getValue().graph().close();
                }
                return mine;
            });
            if (draft != null) {
                draft.close();
            }
            if (verifyGraph != null) {
                verifyGraph.graph().close();
            }
            for (Mistral5Graph g : rewindGraphs) {
                if (g != null) {
                    g.close();
                }
            }
            for (Captured c : draftGraphs) {
                if (c != null) {
                    c.graph().close();
                }
            }
            if (window != null) {
                window.close();
            }
            for (AutoCloseable s : states) {
                try {
                    s.close();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    /** The recurrent states of a sequence after its first {@code tokens}, and the hidden state of the last of them. */
    private record Snapshot(int[] tokens, Tensor[] tails, Tensor[] memories, Tensor hidden) {
        void close() {
            for (int i = 0; i < tails.length; i++) {
                if (tails[i] != null) {
                    tails[i].close();
                    memories[i].close();
                }
            }
            if (hidden != null) {
                hidden.close();
            }
        }
    }

    /** A graph, valid while the caches it addresses keep these capacities. */
    private record Captured(Mistral5Graph graph, long[] capacities) {
    }

    /**
     * The positions a sequence may decode plainly before its draft cache is given up: their hidden states are kept, 11 MB
     * per sequence, until the next round of drafts writes their entries.
     */
    private static final int WINDOW = 1024;

    /** Decode graphs kept, one per set of sessions; four sessions have fifteen sets. */
    private static final int MAX_GRAPHS = 16;
    /** Every rank makes the same calls, so its least recently used graph is the same. */
    private final LinkedHashMap<List<Session>, Captured> graphs = new LinkedHashMap<>(MAX_GRAPHS, 0.75f, true);
    private int created;

    /** Every weight this model loaded. */
    private final java.util.List<Tensor> weights = new java.util.ArrayList<>();
    /** The closed sessions, the longest closed first. */
    private final java.util.ArrayList<Session> idle = new java.util.ArrayList<>();
    private final java.util.List<Session> all = new java.util.ArrayList<>();
    private static final boolean GRAPHS = !"0".equals(System.getenv("SMILE_DECODE_CUDA_GRAPH"));

    private final Mistral5ModelArgs args;
    private final DeepSeekCheckpoint ck;
    private final Block[] blocks;
    private final Mistral5Parallel par;
    private final Tensor embed, readout, norm, head;
    private final Mistral5Drafter drafter;

    /**
     * Loads the model.
     *
     * @param dir     the checkpoint directory ({@code params.json}, {@code consolidated-*.safetensors}).
     * @param layers  the number of leading blocks to load (a slice, for tests); 0 for all.
     * @param devices the devices the blocks are spread over, in order.
     * @throws IOException if the checkpoint cannot be read.
     */
    public Mistral5Model(Path dir, int layers, Device... devices) throws IOException {
        this(dir, layers, false, Mistral5Parallel.SINGLE, devices);
    }

    /**
     * Loads one rank of a model split over the GPUs of a tensor-parallel group; call from one thread per rank and
     * call {@link #forward} and {@link #logits} from all ranks together.
     *
     * @param dir    the checkpoint directory.
     * @param layers the number of leading blocks to load (a slice, for tests); 0 for all.
     * @param group  the group; its size must divide the head counts, the dense widths and the number of experts.
     * @param rank   this thread's rank.
     * @throws IOException if the checkpoint cannot be read.
     */
    public Mistral5Model(Path dir, int layers, TensorParallelGroup group, int rank) throws IOException {
        this(dir, layers, group, rank, false);
    }

    /** As above; {@code draft} also loads the multi-token predictor. */
    Mistral5Model(Path dir, int layers, TensorParallelGroup group, int rank, boolean draft) throws IOException {
        this(dir, layers, draft, new Mistral5Parallel(group, rank, group.tpSize()), group.device(rank));
    }

    Mistral5Model(Path dir, int layers, boolean draft, Mistral5Parallel par, Device... devices) throws IOException {
        this.par = par;
        args = Mistral5ModelArgs.from(dir);
        ck = new DeepSeekCheckpoint(dir, "consolidated.safetensors.index.json");
        int n = layers > 0 ? Math.min(layers, args.blocks().length) : args.blocks().length;
        blocks = new Block[n];
        boolean loaded = false;
        Mx.OWNED.set(weights);
        try {
            embed = weight(ck, "tok_embeddings.weight", devices[0]);
            for (int i = 0; i < n; i++) {
                blocks[i] = new Block(args.blocks()[i], devices[i * devices.length / n]);
            }
            Device last = blocks[n - 1].device;
            readout = Connection.factor(ck, "wide_residual_readout.read_logit", last);
            norm = weight(ck, "norm.weight", last);
            head = scoped(() -> f32(par.chunk(ck.get("output.weight"), 0, last)));
            drafter = draft ? new Mistral5Drafter(ck, args, last, par) : null;
            loaded = true;
        } finally {
            Mx.OWNED.remove();
            if (!loaded) {
                weights.forEach(Tensor::close);
                ck.close();
            }
        }
    }

    /**
     * Creates the state of a new sequence, or hands out a closed one again.
     *
     * @return the session.
     */
    public Session newSession() {
        Session session = idle.isEmpty() ? create() : idle.removeLast();
        session.dropSnapshot();
        return session;
    }

    /**
     * The state for a request: a closed session whose snapshot is a prefix of the prompt, restored, and else a new
     * one, or the longest closed one once there are {@code most}. {@link Session#length} tells what was restored. The
     * ranks of a group make the same calls, so they choose the same session.
     *
     * @param prompt the tokens of the request.
     * @param most   the sessions to keep.
     */
    Session newSession(int[] prompt, int most) {
        Session best = null;
        for (Session s : idle) {
            Snapshot snapshot = s.snapshot;
            // at least the last token of the prompt has to run, for the logits
            if (snapshot != null && snapshot.tokens().length < prompt.length
                    && (best == null || snapshot.tokens().length > best.snapshot.tokens().length)
                    && Arrays.equals(snapshot.tokens(), 0, snapshot.tokens().length,
                            prompt, 0, snapshot.tokens().length)) {
                best = s;
            }
        }
        if (best != null) {
            idle.remove(best);
            restoreSnapshot(best);
            return best;
        }
        Session session = idle.isEmpty() || all.size() < most ? create() : idle.removeFirst();
        session.dropSnapshot();
        return session;
    }

    private Session create() {
        AutoCloseable[] states = new AutoCloseable[blocks.length];
        for (int i = 0; i < blocks.length; i++) {
            states[i] = blocks[i].gdp != null ? new Mistral5Gdp.State() : new Mistral5Dsa.State();
        }
        Session session = new Session(states, created++);
        all.add(session);
        return session;
    }

    /**
     * Remembers the state of a sequence so that a later request that starts with the same tokens can go on from here,
     * after the sequence itself is closed. A sequence keeps one snapshot, the last taken.
     *
     * @param tokens the tokens of the sequence so far.
     */
    void snapshot(Session session, int[] tokens) {
        if (tokens.length != session.length) {
            throw new IllegalArgumentException("a snapshot takes the tokens of the sequence");
        }
        Snapshot old = session.snapshot;
        Tensor[] tails = old != null ? old.tails() : new Tensor[blocks.length];
        Tensor[] memories = old != null ? old.memories() : new Tensor[blocks.length];
        Tensor hidden = old != null ? old.hidden() : null;
        for (int i = 0; i < blocks.length; i++) {
            if (session.states[i] instanceof Mistral5Gdp.State gdp) {
                if (tails[i] == null) {
                    tails[i] = keep(o("aten::clone", gdp.tail()));
                    memories[i] = keep(o("aten::clone", gdp.memory()));
                } else {
                    smile.torch.Native.copy_(tails[i], gdp.tail());
                    smile.torch.Native.copy_(memories[i], gdp.memory());
                }
            }
        }
        // the draft entry of the last position is not written yet: it needs the hidden state
        if (session.unwritten != null && session.unwritten.length == 0) {
            try (Tensor row = narrow(session.window, 0, 0, 1)) {
                if (hidden == null) {
                    hidden = keep(o("aten::clone", row));
                } else {
                    smile.torch.Native.copy_(hidden, row);
                }
            }
        }
        session.snapshot = new Snapshot(tokens.clone(), tails, memories, hidden);
    }

    private void restoreSnapshot(Session session) {
        Snapshot snapshot = session.snapshot;
        int length = snapshot.tokens().length;
        // the caches still hold the rows of these positions; later rows are simply overwritten
        for (int i = 0; i < blocks.length; i++) {
            if (session.states[i] instanceof Mistral5Gdp.State gdp) {
                gdp.load(snapshot.tails()[i], snapshot.memories()[i]);
            } else {
                ((Mistral5Dsa.State) session.states[i]).truncate(length);
            }
        }
        session.length = length;
        if (drafter != null && snapshot.hidden() != null) {
            session.draft.truncate(length - 1);
            try (Tensor row = narrow(session.window, 0, 0, 1)) {
                smile.torch.Native.copy_(row, snapshot.hidden());
            }
            session.unwritten = new int[0];
        }
    }

    /** Frees the closed sessions, so that the next ones start with fresh caches. */
    void forgetIdle() {
        idle.forEach(Session::free);
        all.removeAll(idle);
        idle.clear();
    }

    /**
     * Appends tokens to a sequence.
     *
     * @param tokens  the new token ids.
     * @param session the sequence state, extended.
     * @param trace   if not {@code null}, receives a CPU copy of the streams after each block ({@code block.i}) and
     *                of the normalized hidden state ({@code hidden}).
     * @return {@code [T, dim]} the normalized hidden states, bfloat16; the caller owns the tensor.
     */
    public Tensor forward(int[] tokens, Session session, Map<String, Tensor> trace) {
        return scopedAll(() -> {
            Tensor ids = Tensor.of(tokens, tokens.length).to(embed.device());
            Tensor hidden = run(embeddings(ids), new Session[]{session}, null, trace);
            session.length += tokens.length;
            return new Tensor[]{hidden};
        })[0];
    }

    /**
     * Appends one token to each of several sequences.
     *
     * @param tokens the new token of each sequence.
     * @param batch  the sequences, extended.
     * @return {@code [batch, dim]} the normalized hidden states, bfloat16; the caller owns the tensor.
     */
    Tensor forward(int[] tokens, Session[] batch) {
        if (tokens.length != batch.length) {
            throw new IllegalArgumentException("one token per sequence");
        }
        return scopedAll(() -> {
            Tensor ids = Tensor.of(tokens, tokens.length).to(embed.device());
            Tensor hidden = run(embeddings(ids), batch, null, null);
            for (Session session : batch) {
                session.length++;
            }
            for (int i = 0; i < batch.length; i++) {
                defer(batch[i], tokens[i], hidden, i);
            }
            return new Tensor[]{hidden};
        })[0];
    }

    /** The embeddings of tokens. */
    private Tensor embeddings(Tensor ids) {
        return o("aten::index_select", embed, 0L, ids);
    }

    /** Where the sequences start: the device of the embeddings. */
    Device device() {
        return embed.device();
    }

    /** The blocks and the readout; the scope of the caller owns the result. */
    private Tensor run(Tensor e, Session[] batch, Tensor at, Map<String, Tensor> trace) {
        Tensor streams = o("aten::repeat", e, new long[]{1, args.streams()});
        for (int i = 0; i < blocks.length; i++) {
            Block block = blocks[i];
            Tensor in = streams;
            int layer = i;
            streams = scopedAll(() -> new Tensor[]{
                    block.forward(in.to(block.device), batch, layer, at)})[0];
            in.close();
            if (trace != null) {
                trace.put("block." + i, keep(o("aten::clone", streams).to(Device.CPU())));
            }
        }
        Tensor hidden = read(streams, readout, norm);
        if (trace != null) {
            trace.put("hidden", keep(o("aten::clone", hidden).to(Device.CPU())));
        }
        return hidden;
    }

    /**
     * Whether single-token steps of this model can be captured: every block on one CUDA device, the routed experts on
     * the Marlin kernel and no reference path in between. {@code SMILE_DECODE_CUDA_GRAPH=0} disables it.
     */
    boolean supportsGraph() {
        boolean oneDevice = true;
        for (Block block : blocks) {
            oneDevice &= block.device.isCUDA() && block.device.index() == embed.device().index();
        }
        return GRAPHS && oneDevice && !TIMING && smile.torch.Native.cudaGraphAvailable()
                && java.util.Arrays.stream(blocks).allMatch(b -> b.moe == null || b.moe.capturable())
                && java.util.Arrays.stream(blocks).allMatch(b -> b.gdp == null || b.gdp.capturable())
                && Mistral5Dsa.capturable();
    }

    /**
     * Makes room in the caches for one more token, as a capturable step needs.
     *
     * @return the capacity of the caches.
     */
    long reserve(Session session) {
        for (int i = 0; i < blocks.length; i++) {
            if (blocks[i].dsa != null) {
                Mistral5Dsa.State state = (Mistral5Dsa.State) session.states[i];
                blocks[i].dsa.reserve(state, session.length + 1);
                session.capacity = state.capacity();
            }
        }
        return session.capacity;
    }

    /** The sessions of a batch in the order their graph takes them. */
    private static List<Session> ordered(Session[] batch) {
        Session[] sorted = batch.clone();
        Arrays.sort(sorted, Comparator.comparingInt(s -> s.serial));
        return List.of(sorted);
    }

    /** {@code null}, or the graph of these sessions, dropped if a cache has grown since its capture. */
    private Mistral5Graph graph(List<Session> key) {
        Captured captured = graphs.get(key);
        if (captured == null) {
            return null;
        }
        for (int i = 0; i < key.size(); i++) {
            // the buffers the graph addresses are gone, whether they grew in a decode step or during a prefill
            if (captured.capacities()[i] != dsaCapacity(key.get(i))) {
                graphs.remove(key);
                captured.graph().close();
                return null;
            }
        }
        return captured.graph();
    }

    private long dsaCapacity(Session session) {
        for (int i = 0; i < blocks.length; i++) {
            if (blocks[i].dsa != null) {
                return ((Mistral5Dsa.State) session.states[i]).capacity();
            }
        }
        return 0;
    }

    void prepareGraph(Session session, java.util.concurrent.CyclicBarrier barrier) throws Exception {
        prepareGraph(new Session[]{session}, barrier);
    }

    /**
     * Makes a batch ready for {@link #replay}: grows its caches if needed and captures the decode graph if there is
     * none for this set of sessions. Each session must hold at least one token. With several ranks all call this
     * together.
     *
     * @param barrier shared by the ranks of a group, or {@code null}.
     */
    void prepareGraph(Session[] batch, java.util.concurrent.CyclicBarrier barrier) throws Exception {
        for (Session session : batch) {
            reserve(session);
        }
        List<Session> key = ordered(batch);
        if (graph(key) == null) {
            if (graphs.size() >= MAX_GRAPHS) {
                var oldest = graphs.entrySet().iterator();
                Captured dropped = oldest.next().getValue();
                oldest.remove();
                dropped.graph().close();
            }
            long[] capacities = key.stream().mapToLong(this::dsaCapacity).toArray();
            Session[] rows = key.toArray(Session[]::new);
            Mistral5Graph graph = Mistral5Graph.capture(embed.device(), rows.length,
                    key.stream().mapToLong(Session::length).toArray(), (ids, at) -> step(ids, at, rows),
                    () -> save(rows), () -> restore(rows), barrier);
            graphs.put(key, new Captured(graph, capacities));
        }
    }

    /**
     * Whether this set of sessions has a decode graph, possibly one that has to be captured again. Changes nothing, so
     * that asking one rank leaves the caches of all ranks alike.
     */
    boolean hasGraph(Session[] batch) {
        return graphs.containsKey(ordered(batch));
    }

    Tensor replay(int token, Session session) {
        return replay(new int[]{token}, new Session[]{session});
    }

    /**
     * Appends one token to each sequence by replaying the batch's graph; {@link #prepareGraph} must have run for
     * these positions.
     *
     * @return {@code [batch, vocabulary]} float32 logits in the order of {@code batch}; the caller owns the tensor.
     */
    Tensor replay(int[] tokens, Session[] batch) {
        List<Session> key = ordered(batch);
        long[] ids = new long[batch.length];
        long[] positions = new long[batch.length];
        long[] rows = new long[batch.length];
        boolean reordered = false;
        for (int i = 0; i < batch.length; i++) {
            int row = key.indexOf(batch[i]);
            rows[i] = row;
            ids[row] = tokens[i];
            positions[row] = batch[i].length;
            reordered |= row != i;
        }
        Mistral5Graph graph = graphs.get(key).graph();
        Tensor logits = graph.replay(ids, positions);
        for (int i = 0; i < batch.length; i++) {
            advance(batch[i]);
            defer(batch[i], tokens[i], graph.output(0), (int) rows[i]);
        }
        if (!reordered) {
            return logits;
        }
        try (logits; Tensor index = Tensor.of(rows, rows.length).to(logits.device())) {
            return smile.torch.Aten.one("aten::index_select", logits, 0L, index);
        }
    }

    /** The normalized hidden state {@code [1, dim]} of a session's last replay alone, a view of the graph's buffer. */
    Tensor replayedHidden(Session session) {
        return graphs.get(List.of(session)).graph().output(0);
    }

    Tensor[] step(Tensor ids, Tensor at, Session session) {
        return step(ids, at, new Session[]{session});
    }

    /** The step a graph captures: {@code {hidden, logits}} of the tokens in {@code ids} at the positions {@code at}. */
    Tensor[] step(Tensor ids, Tensor at, Session[] batch) {
        return scopedAll(() -> {
            Tensor hidden = run(embeddings(ids), batch, at, null);
            return new Tensor[]{hidden, logits(hidden)};
        });
    }

    private void save(Session[] batch) {
        for (Session session : batch) {
            save(session);
        }
    }

    private void restore(Session[] batch) {
        for (Session session : batch) {
            restore(session);
        }
    }

    /** Remembers the recurrent states so that the rehearsal before a capture can be undone. */
    void save(Session session) {
        for (AutoCloseable s : session.states) {
            if (s instanceof Mistral5Gdp.State gdp) {
                gdp.save();
            }
        }
    }

    void restore(Session session) {
        for (AutoCloseable s : session.states) {
            if (s instanceof Mistral5Gdp.State gdp) {
                gdp.restore();
            }
        }
    }

    /** Counts the position a capturable step has written. */
    void advance(Session session) {
        for (AutoCloseable s : session.states) {
            if (s instanceof Mistral5Dsa.State dsa) {
                dsa.advance(1);
            }
        }
        session.length++;
    }

    /** Whether the multi-token predictor is loaded. */
    boolean hasDrafter() {
        return drafter != null;
    }

    /**
     * {@link #forward} of new positions of a sequence that also writes their draft entries, so that the sequence can
     * be speculated.
     */
    Tensor prefill(int[] tokens, Session session) {
        return prefill(tokens, session, null, null);
    }

    /**
     * {@link #prefill(int[], Session)} for tokens some of which stand for image features.
     *
     * @param features {@code [k, dim]} the features that replace embeddings, or {@code null}.
     * @param where    the {@code k} indices into {@code tokens} they replace.
     */
    Tensor prefill(int[] tokens, Session session, Tensor features, long[] where) {
        return scopedAll(() -> {
            Tensor ids = Tensor.of(tokens, tokens.length).to(embed.device());
            Tensor e = embeddings(ids);
            if (features != null) {
                Tensor index = Tensor.of(where, where.length).to(embed.device());
                e = o("aten::index_copy", e, 0L, index, bf16(features));
            }
            Tensor hidden = run(e, new Session[]{session}, null, null);
            session.length += tokens.length;
            if (drafter != null) {
                Tensor inputs = e;
                scopedAll(() -> {
                    absorb(tokens, inputs, hidden.to(embed.device()), session);
                    return new Tensor[0];
                });
            }
            return new Tensor[]{hidden};
        })[0];
    }

    /**
     * Writes the draft entries that new positions complete: the one that waited for {@code tokens[0]} and those of all
     * but the last new position, which waits for the next token.
     *
     * @param tokens the tokens at the new positions.
     * @param inputs {@code [T, dim]} their embeddings.
     * @param hidden {@code [T, dim]} their hidden states.
     */
    private void absorb(int[] tokens, Tensor inputs, Tensor hidden, Session session) {
        int t = tokens.length;
        boolean first = session.length == t;
        if (!first && (session.unwritten == null || session.unwritten.length != 0)) {
            return;                 // the sequence has decoded without the drafter: it cannot be speculated any more
        }
        if (session.window == null) {
            session.window = keep(zeros(hidden.device(), WINDOW, hidden.size(1)).to(ScalarType.BFloat16));
        }
        int from = first ? 1 : 0;
        if (t > from) {
            Tensor states = first ? narrow(hidden, 0, 0, t - 1)
                    : t == 1 ? narrow(session.window, 0, 0, 1)
                    : cat(0, narrow(session.window, 0, 0, 1), narrow(hidden, 0, 0, t - 1));
            drafter.forward(narrow(inputs, 0, from, t - from), states, session.draft, null);
        }
        smile.torch.Native.copy_(narrow(session.window, 0, 0, 1), narrow(hidden, 0, t - 1, 1));
        session.unwritten = new int[0];
    }

    /**
     * Keeps what the draft entry of a position decoded plainly needs: the token and, from row {@code row} of
     * {@code hidden}, the hidden state. The next round of drafts writes it.
     */
    private void defer(Session session, int token, Tensor hidden, int row) {
        int[] unwritten = session.unwritten;
        if (unwritten == null) {
            return;
        }
        if (unwritten.length + 1 >= WINDOW) {
            session.unwritten = null;           // the sequence has left speculation for good
            return;
        }
        try (Tensor to = narrow(session.window, 0, unwritten.length + 1, 1);
             Tensor from = narrow(hidden, 0, row, 1)) {
            smile.torch.Native.copy_(to, from);
        }
        session.unwritten = Arrays.copyOf(unwritten, unwritten.length + 1);
        session.unwritten[unwritten.length] = token;
    }

    /** Writes all but the last of the unwritten entries, so that a round of drafts takes a single row. */
    private void catchUp(Session session) {
        int[] tokens = session.unwritten;
        scopedAll(() -> {
            Tensor ids = Tensor.of(tokens, tokens.length).to(embed.device());
            drafter.forward(o("aten::index_select", embed, 0L, ids), narrow(session.window, 0, 0, tokens.length),
                    session.draft, null);
            Tensor last = o("aten::clone", narrow(session.window, 0, tokens.length, 1));
            smile.torch.Native.copy_(narrow(session.window, 0, 0, 1), last);
            return new Tensor[0];
        });
        session.unwritten = new int[0];
    }

    /** Whether the sequence's draft cache holds an entry for every position before those of the window. */
    boolean canDraft(Session session) {
        return drafter != null && session.unwritten != null
                && session.draft.length() == session.length - session.unwritten.length - 1;
    }

    /** The tokens a round of drafts takes: those of the unwritten entries, the last of them the next token. */
    private long[] draftTokens(Session session, int token) {
        long[] ids = new long[session.unwritten.length + 1];
        for (int i = 0; i < session.unwritten.length; i++) {
            ids[i] = session.unwritten[i];
        }
        ids[ids.length - 1] = token;
        return ids;
    }

    private static long[] range(long from, int count) {
        long[] positions = new long[count];
        Arrays.setAll(positions, i -> from + i);
        return positions;
    }

    /**
     * One round of drafts: writes the unwritten entries and the next token's, then drafts token after token.
     *
     * @param ids   {@code [rows]} from {@link #draftTokens}.
     * @param at    {@code null}, or {@code [rows + depth - 1]} the positions of the entries the round writes.
     * @return {@code {[depth]}}, the drafts.
     */
    private Tensor[] draftStep(Tensor ids, Tensor at, Session session, int depth) {
        return scopedAll(() -> {
            long rows = ids.size(0);
            Tensor out = drafter.forward(o("aten::index_select", embed, 0L, ids),
                    narrow(session.window, 0, 0, rows), session.draft, at == null ? null : narrow(at, 0, 0, rows));
            Tensor hidden = narrow(out, 0, rows - 1, 1);
            Tensor[] drafts = new Tensor[depth];
            drafts[0] = o("aten::argmax", logits(hidden), -1L);
            for (int i = 1; i < depth; i++) {
                hidden = drafter.forward(o("aten::index_select", embed, 0L, drafts[i - 1]), hidden, session.draft,
                        at == null ? null : narrow(at, 0, rows + i - 1, 1));
                drafts[i] = o("aten::argmax", logits(hidden), -1L);
            }
            return new Tensor[]{cat(0, drafts)};
        });
    }

    /** Whether a captured round of drafts takes {@code rows} rows and drafts {@code depth} tokens. */
    private static boolean graphed(int rows, int depth) {
        return depth == Mistral5.DRAFTS && rows <= Mistral5.DRAFTS + 1;    // as many as an accepted round leaves
    }

    private long[] speculationCapacities(Session session) {
        return new long[]{dsaCapacity(session), session.draft.capacity()};
    }

    /** {@code captured} if its graph still addresses the session's caches, else {@code null}, the graph closed. */
    private Captured valid(Captured captured, Session session) {
        if (captured != null && !Arrays.equals(captured.capacities(), speculationCapacities(session))) {
            captured.graph().close();
            return null;
        }
        return captured;
    }

    /**
     * Makes room in both caches for a round of {@code depth} drafts and captures the graphs the round needs, if the
     * round is one that is captured. With several ranks all call this together.
     *
     * @return whether the round runs on graphs.
     */
    boolean prepareSpeculation(Session session, int depth, java.util.concurrent.CyclicBarrier barrier)
            throws Exception {
        for (int i = 0; i < blocks.length; i++) {
            if (blocks[i].dsa != null) {
                blocks[i].dsa.reserve((Mistral5Dsa.State) session.states[i], session.length + depth + 1);
                session.capacity = ((Mistral5Dsa.State) session.states[i]).capacity();
            }
        }
        drafter.reserve(session.draft, session.length + depth + 1);
        // the entries of an accepted round go with the next one; those of plain steps are written first
        if (session.unwritten.length > Mistral5.DRAFTS) {
            catchUp(session);
        }
        int rows = session.unwritten.length + 1;
        if (!graphed(rows, depth) || barrier == null && par.world() > 1 || !supportsGraph()) {
            return false;
        }
        Session[] one = {session};
        session.draftGraphs[rows] = valid(session.draftGraphs[rows], session);
        if (session.draftGraphs[rows] == null) {
            Mistral5Graph graph = Mistral5Graph.capture(embed.device(), rows,
                    range(session.draft.length(), rows + depth - 1),
                    (ids, at) -> draftStep(ids, at, session, depth), () -> {
                    }, () -> {
                    }, barrier);
            session.draftGraphs[rows] = new Captured(graph, speculationCapacities(session));
        }
        session.verifyGraph = valid(session.verifyGraph, session);
        if (session.verifyGraph == null) {
            // a rehearsal of a verify writes rows of the window that the draft of this round still has to read
            Tensor window = o("aten::clone", session.window);
            try {
                Mistral5Graph graph = Mistral5Graph.capture(embed.device(), depth + 1,
                        range(session.length, depth + 1), (ids, at) -> verifyStep(ids, at, session),
                        () -> save(one), () -> {
                            restore(one);
                            smile.torch.Native.copy_(session.window, window);
                        }, barrier);
                session.verifyGraph = new Captured(graph, speculationCapacities(session));
            } finally {
                window.close();
            }
        }
        return true;
    }

    /**
     * Drafts the tokens after {@code token}, the next token of the sequence. It writes the draft entries up to the last
     * position, which {@code token} completes; the entries of the further drafts are dropped again.
     *
     * @param graph whether {@link #prepareSpeculation} returned true for this round.
     * @return {@code depth} drafts.
     */
    int[] draft(int token, Session session, int depth, boolean graph) {
        long[] tokens = draftTokens(session, token);
        long entries = session.draft.length();
        Tensor drafts;
        if (graph) {
            drafts = session.draftGraphs[tokens.length].graph()
                    .replay(tokens, range(entries, tokens.length + depth - 1));
        } else {
            try (Tensor ids = Tensor.of(tokens, tokens.length).to(embed.device())) {
                drafts = draftStep(ids, null, session, depth)[0];
            }
        }
        session.draft.truncate(entries + tokens.length);
        try (drafts; Tensor host = drafts.to(Device.CPU())) {
            return Arrays.stream(host.longArray()).mapToInt(Math::toIntExact).toArray();
        }
    }

    /** The target over the next token and its drafts: {@code {logits}}; the hidden states go to the window. */
    private Tensor[] verifyStep(Tensor ids, Tensor at, Session session) {
        for (AutoCloseable s : session.states) {
            if (s instanceof Mistral5Gdp.State gdp) {
                gdp.record();
            }
        }
        return scopedAll(() -> {
            Tensor hidden = run(embeddings(ids), new Session[]{session}, at, null);
            smile.torch.Native.copy_(narrow(session.window, 0, 0, hidden.size(0)), hidden);
            return new Tensor[]{logits(hidden)};
        });
    }

    /**
     * Appends the next token and its drafts, keeping what {@link #accept} needs to take some back.
     *
     * @return {@code [T, vocabulary]} float32 logits; the caller owns the tensor.
     */
    Tensor verify(int[] tokens, Session session, boolean graph) {
        Tensor logits;
        if (graph) {
            long[] ids = Arrays.stream(tokens).asLongStream().toArray();
            logits = session.verifyGraph.graph().replay(ids, range(session.length, tokens.length));
            for (AutoCloseable s : session.states) {
                if (s instanceof Mistral5Dsa.State dsa) {
                    dsa.advance(tokens.length);
                }
            }
        } else {
            try (Tensor ids = Tensor.of(tokens, tokens.length).to(embed.device())) {
                logits = verifyStep(ids, null, session)[0];
            }
        }
        session.length += tokens.length;
        return logits;
    }

    /**
     * Keeps the first {@code kept} positions of the last {@link #verify} and takes back the others.
     *
     * @param tokens the verified tokens.
     * @param kept   how many to keep, at least one: the next token itself is always right.
     * @param graph  whether {@link #prepareSpeculation} returned true for this round.
     */
    void accept(int[] tokens, int kept, Session session, boolean graph) throws Exception {
        int extra = tokens.length - kept;
        if (extra > 0) {
            rewind(session, kept, graph);
            for (AutoCloseable s : session.states) {
                if (s instanceof Mistral5Dsa.State dsa) {
                    dsa.truncate(dsa.length() - extra);
                }
            }
            session.length -= extra;
        }
        // the entry of the next token was written by the draft; the accepted ones are written again, truly
        session.unwritten = Arrays.copyOfRange(tokens, 1, kept);
    }

    /** Brings the recurrent states back to the first {@code kept} positions of the recorded window. */
    private void rewind(Session session, int kept, boolean graph) throws Exception {
        if (graph && kept <= Mistral5.DRAFTS) {
            if (session.rewindGraphs[kept] == null) {
                Session[] one = {session};
                // the step has no collectives, so a rank captures on its own
                session.rewindGraphs[kept] = Mistral5Graph.capture(embed.device(), 1, new long[1], (ids, at) -> {
                    rewindStep(session, kept);
                    return new Tensor[]{o("aten::clone", at)};
                }, () -> save(one), () -> restore(one), null);
            }
            session.rewindGraphs[kept].replay(new long[1], new long[1]).close();
        } else {
            rewindStep(session, kept);
        }
    }

    private void rewindStep(Session session, int kept) {
        scopedAll(() -> {
            for (int i = 0; i < blocks.length; i++) {
                if (session.states[i] instanceof Mistral5Gdp.State gdp) {
                    blocks[i].gdp.rewind(gdp, kept);
                }
            }
            return new Tensor[0];
        });
    }

    /**
     * The output layer.
     *
     * @param hidden {@code [T, dim]} from {@link #forward}.
     * @return {@code [T, vocabulary]} float32 logits; the caller owns the tensor.
     */
    public Tensor logits(Tensor hidden) {
        if (par.world() == 1) {
            return linear(f32(hidden), head);
        }
        return scopedAll(() -> {
            // every rank scores its rows of the output matrix; the sum of the padded pieces is the whole
            Tensor full = zeros(head.device(), hidden.size(0), args.vocabSize());
            Tensor part = linear(f32(hidden), head);
            smile.torch.Native.copy_(narrow(full, 1, par.rank() * head.size(0), head.size(0)), part);
            return new Tensor[]{par.sum(full)};
        })[0];
    }

    /** The stage times since the last call ({@code MISTRAL5_STAGE_TIMING=1}), in milliseconds. */
    static String stageReport() {
        var sb = new StringBuilder();
        STAGES.forEach((name, t) -> sb.append(String.format("%s %.1f ms/%d  ", name, t[0] / 1e6, t[1])));
        STAGES.clear();
        return sb.toString();
    }

    /** The mixture of the streams picked by a read, normalized. */
    private Tensor read(Tensor streams, Tensor factor, Tensor weight) {
        if (FUSED) {
            Tensor fused = smile.torch.Native.mistralStreamRead(streams, factor, weight, args.normEps());
            if (fused != null) {
                return fused;
            }
        }
        Tensor s = reshape(f32(streams), -1, args.streams(), args.dim());
        Tensor mix = o("aten::sum.dim_IntList", mul(s, reshape(factor, 1, args.streams(), 1)), new long[]{1}, false);
        return rms(mix, weight, args.normEps());
    }

    /** Decays every stream a little and adds the update to each with its own gain. */
    private Tensor write(Tensor streams, Tensor update, Connection c) {
        if (FUSED) {
            Tensor fused = smile.torch.Native.mistralStreamWrite(streams, update, c.gain(), c.decay());
            if (fused != null) {
                return fused;
            }
        }
        Tensor s = reshape(f32(streams), -1, args.streams(), args.dim());
        Tensor next = add(mul(s, reshape(c.decay(), 1, args.streams(), 1)),
                mul(unsqueeze(f32(update), 1), reshape(c.gain(), 1, args.streams(), 1)));
        return bf16(reshape(next, streams.shape()));
    }

    @Override
    public void close() throws IOException {
        graphs.values().forEach(c -> c.graph().close());
        graphs.clear();
        all.forEach(Session::free);
        all.clear();
        idle.clear();
        weights.forEach(Tensor::close);
        weights.clear();
        ck.close();
    }
}
