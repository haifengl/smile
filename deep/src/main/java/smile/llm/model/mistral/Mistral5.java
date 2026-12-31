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
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.llm.*;
import smile.llm.cache.KvCachePool;
import smile.llm.engine.ModelExecutor;
import smile.llm.engine.Sampling;
import smile.llm.parallel.ParallelConfig;
import smile.llm.parallel.TensorParallelGroup;
import smile.llm.template.MistralChatEncoder;
import smile.torch.Aten;

/**
 * Mistral 5 Flash behind the chat and engine interfaces: text in, text out, tensor and expert parallel over the given
 * GPUs with one thread per GPU. The requests of a decode step run as one batch; a request that decodes alone can be
 * speculated with the bundled multi-token predictor. A request that starts with an earlier one's prompt goes on from there.
 * There is no image input yet.
 *
 * @author Haifeng Li
 */
public final class Mistral5 implements LanguageModel, ModelExecutor, AutoCloseable {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(Mistral5.class);
    /** How long the other ranks get to finish once one has failed. */
    private static final long RANK_GRACE_NANOS = TimeUnit.SECONDS.toNanos(10);
    /**
     * Where prefill takes the snapshot that later requests start from, counted from the end of the prompt: the next
     * turn of a chat starts with this prompt but may render its last tokens differently.
     */
    private static final int SNAPSHOT_GAP = 32;
    /**
     * The steps a batch of several requests decodes eagerly before its graph is captured. A capture costs about as much
     * as ten eager steps, and while requests start and finish most sets of them last only a few.
     */
    private static final int CAPTURE_AFTER = 8;
    /** The drafts per round the predictor was made for. */
    static final int DRAFTS = 3;
    /** Longest prefill piece run at once, which bounds the memory of activations. */
    private static final int CHUNK = 2048;

    private final String name;
    private final Mistral5ModelArgs args;
    private final Mistral5Tokenizer tokenizer;
    private final MistralChatEncoder encoder = new MistralChatEncoder();
    private final int maxSeqLen;
    private final int maxSessions;
    final TensorParallelGroup group;
    private final ExecutorService[] workers;
    final Mistral5Model[] replicas;
    final Map<Integer, Mistral5Model.Session[]> sessions = new ConcurrentHashMap<>();
    private volatile boolean graphsFailed;
    /** The sessions of the last decode step, and for how many steps in a row they have been the same. */
    private Set<Mistral5Model.Session> composition = Set.of();
    private int repeats;
    private volatile boolean prefixReuse = true;
    /** The failure that left the ranks out of step, if any. */
    private volatile Throwable broken;
    private final AtomicInteger nextId = new AtomicInteger(1);

    private Mistral5(Path dir, int layers, int maxSeqLen, byte[] devices, int maxSessions, boolean speculative)
            throws IOException {
        this.args = Mistral5ModelArgs.from(dir);
        this.tokenizer = Mistral5Tokenizer.of(dir);
        this.name = dir.getFileName().toString();
        this.maxSeqLen = maxSeqLen > 0 ? Math.min(maxSeqLen, args.maxSeqLen()) : args.maxSeqLen();
        this.maxSessions = maxSessions;
        int ranks = devices.length;
        this.group = ranks > 1 ? new TensorParallelGroup(ParallelConfig.tensorParallel(devices)) : null;
        this.workers = new ExecutorService[ranks];
        this.replicas = new Mistral5Model[ranks];
        for (int r = 0; r < ranks; r++) {
            int rank = r;
            workers[r] = Executors.newSingleThreadExecutor(task -> {
                Thread t = new Thread(task, "mistral5-rank-" + rank);
                t.setDaemon(true);
                return t;
            });
        }
        onAllRanks(rank -> {
            try {
                replicas[rank] = group == null
                        ? new Mistral5Model(dir, layers, speculative, Mistral5Parallel.SINGLE, Device.CUDA(devices[0]))
                        : new Mistral5Model(dir, layers, group, rank, speculative);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return null;
        });
        warmUp();
    }

    /**
     * Captures the decode graph of the first request and replays it once, which takes seconds the first time in a
     * process. The request that follows takes over the session and its graph.
     */
    private void warmUp() {
        int[] bos = {tokenizer.specialId("<s>")};
        int id = bind(bos, 2);
        try {
            prefill(id, bos, 0).close();
            decodeStep(new int[]{id}, bos, new int[]{1}).close();
        } finally {
            evict(id);
        }
    }

    /**
     * Loads a checkpoint in Mistral's format ({@code params.json}, {@code tekken.json}, consolidated safetensors).
     *
     * @param checkpointDir the checkpoint directory.
     * @param layers        the number of blocks to keep (0 = all), for slices.
     * @param maxSeqLen     the longest sequence served (0 = the checkpoint's).
     * @param devices       the GPUs, one rank each; the head counts, expert count and dense widths must divide evenly.
     * @param maxSessions   the number of concurrent requests.
     * @param speculative   whether to load the multi-token predictor for speculative decoding.
     * @return the model.
     * @throws IOException if the checkpoint cannot be read.
     */
    public static Mistral5 build(String checkpointDir, int layers, int maxSeqLen, byte[] devices, int maxSessions,
                                 boolean speculative) throws IOException {
        return new Mistral5(Path.of(checkpointDir), layers, maxSeqLen, devices, Math.max(1, maxSessions), speculative);
    }

    /**
     * Runs a task on every rank thread and returns the results in rank order.
     *
     * <p>The ranks meet in collectives, so a rank that fails leaves the others waiting for ever. They are given a
     * grace period, then the communicator is aborted, which releases them. A failure that was not the same for all
     * ranks leaves the model unusable.
     */
    <T> List<T> onAllRanks(IntFunction<T> task) {
        Throwable earlier = broken;
        if (earlier != null) {
            throw new IllegalStateException("the model is unusable after a GPU rank failed; load it again", earlier);
        }
        return runOnAllRanks(task);
    }

    private <T> List<T> runOnAllRanks(IntFunction<T> task) {
        List<Future<T>> futures = new ArrayList<>();
        // all ranks must take the calls of concurrent requests in the same order
        synchronized (workers) {
            for (int r = 0; r < workers.length; r++) {
                int rank = r;
                futures.add(workers[r].submit(() -> task.apply(rank)));
            }
        }
        long deadline = 0;
        while (!futures.stream().allMatch(Future::isDone)) {
            if (deadline == 0 && futures.stream().anyMatch(f -> f.state() == Future.State.FAILED)) {
                deadline = System.nanoTime() + RANK_GRACE_NANOS;
            }
            if (deadline != 0 && System.nanoTime() > deadline) {
                break;
            }
            LockSupport.parkNanos(20_000);
        }
        Throwable failure = futures.stream().filter(f -> f.state() == Future.State.FAILED)
                .map(Future::exceptionNow).findFirst().orElse(null);
        if (failure == null) {
            return futures.stream().map(Future::resultNow).toList();
        }
        logger.error("Mistral 5 rank task failed", failure);
        boolean stuck = !futures.stream().allMatch(Future::isDone);
        boolean uneven = stuck || futures.stream().anyMatch(f -> f.state() == Future.State.SUCCESS);
        if (group != null && uneven) {
            broken = failure;
            if (group.abort()) {
                awaitDone(futures);
            }
            if (!futures.stream().allMatch(Future::isDone)) {
                logger.error("Mistral 5 ranks are still stuck in a collective; restart the process");
            }
        }
        throw new RuntimeException(failure);
    }

    private static <T> void awaitDone(List<Future<T>> futures) {
        long deadline = System.nanoTime() + RANK_GRACE_NANOS;
        while (!futures.stream().allMatch(Future::isDone) && System.nanoTime() < deadline) {
            LockSupport.parkNanos(1_000_000);
        }
    }

    /** Rank 0's result of a task run on every rank; the others are closed. */
    private Tensor onRanks(IntFunction<Tensor> task) {
        List<Tensor> results = onAllRanks(task);
        for (int r = 1; r < results.size(); r++) {
            if (results.get(r) != null) {
                results.get(r).close();
            }
        }
        return results.get(0);
    }

    private Mistral5Model.Session[] session(int requestId) {
        Mistral5Model.Session[] s = sessions.get(requestId);
        if (s == null) {
            throw new IllegalArgumentException("unknown request " + requestId);
        }
        return s;
    }

    @Override
    public String family() {
        return "mistral";
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public int maxSeqLen() {
        return maxSeqLen;
    }

    @Override
    public int[] encodeChat(Message... dialog) {
        return encodeChat(dialog, null);
    }

    @Override
    public int[] encodeChat(Message[] dialog, ChatOptions options) {
        return encoder.encodeIds(Arrays.asList(dialog), options, tokenizer::specialId, tokenizer::encode);
    }

    @Override
    public boolean repliesMayOpenReasoning() {
        return true;
    }

    @Override
    public ChatCompletion generate(int[] prompt, int maxGenLen, double temperature, double topp, boolean logprobs,
                                   long seed, GenerationListener listener, BooleanSupplier cancelRequested) {
        if (prompt == null || prompt.length == 0) {
            throw new IllegalArgumentException("prompt must not be empty");
        }
        if (logprobs) {
            throw new UnsupportedOperationException("logprobs are not supported yet");
        }
        if (prompt.length > maxSeqLen) {
            throw new IllegalArgumentException("The prompt length is greater than max_seq_len");
        }
        int maxGen = Math.max(0, Math.min(maxGenLen, maxSeqLen - prompt.length));
        int id = bind(prompt, prompt.length + maxGen);
        List<Integer> out = new ArrayList<>();
        boolean stopped = false;
        try {
            if (listener != null) {
                listener.onInputTokens(prompt.length);
                listener.onCachedInputTokens(prefixLen(id));
            }
            if (maxGen > 0) {
                int next = sample(prefill(id, prompt, prefixLen(id)), temperature, topp);
                int position = prompt.length;
                while (true) {
                    if (cancelRequested != null && cancelRequested.getAsBoolean()) {
                        throw new CancellationException("generation cancelled");
                    }
                    int token = next;
                    if (Arrays.stream(stopTokens()).anyMatch(s -> s == token)) {
                        stopped = true;
                        break;
                    }
                    out.add(token);
                    if (out.size() >= maxGen) {
                        break;
                    }
                    next = sample(decodeStep(new int[]{id}, new int[]{token}, new int[]{position++}), temperature, topp);
                }
            }
            int[] completion = out.stream().mapToInt(Integer::intValue).toArray();
            String text = display(completion);
            if (listener != null) {
                listener.onGeneratedTokens(completion.length);
                if (completion.length > 0) {
                    listener.onText(text);
                }
            }
            return new ChatCompletion(name, text, prompt, completion,
                    stopped ? FinishReason.stop : FinishReason.length, null);
        } finally {
            evict(id);
        }
    }

    @Override
    public ChatCompletion chat(Message[] dialog, int maxGenLen, double temperature, double topp, boolean logprobs,
                               long seed, GenerationListener listener, BooleanSupplier cancelRequested) {
        return generate(encodeChat(dialog), maxGenLen, temperature, topp, logprobs, seed, listener, cancelRequested);
    }

    private static int sample(Tensor logits, double temperature, double topp) {
        try (logits) {
            return Sampling.sampleTokenIds(logits, temperature, topp)[0];
        }
    }

    private String display(int[] tokens) {
        try {
            return tokenizer.tryDecode(tokens, true);
        } catch (java.nio.charset.CharacterCodingException e) {
            return tokenizer.decode(tokens);
        }
    }

    @Override
    public LanguageModel model() {
        return this;
    }

    @Override
    public KvCachePool kvCachePool() {
        return null;
    }

    @Override
    public int padToken() {
        return tokenizer.pad();
    }

    @Override
    public int[] stopTokens() {
        return tokenizer.stopTokens();
    }

    @Override
    public String decode(int[] tokens) {
        return tokenizer.decode(tokens);
    }

    @Override
    public String tryDecode(int[] tokens, boolean skipSpecial) throws java.nio.charset.CharacterCodingException {
        return tokenizer.tryDecode(tokens, skipSpecial);
    }

    @Override
    public int bind(int[] prompt, int totalCapacity) {
        if (totalCapacity > maxSeqLen) {
            throw new IllegalArgumentException("capacity " + totalCapacity + " exceeds max_seq_len " + maxSeqLen);
        }
        if (sessions.size() >= maxSessions) {
            throw new IllegalStateException("all " + maxSessions + " request slots are in use");
        }
        int id = nextId.getAndIncrement();
        boolean reuse = prefixReuse;
        sessions.put(id, onAllRanks(rank -> reuse ? replicas[rank].newSession(prompt, maxSessions)
                : replicas[rank].newSession()).toArray(Mistral5Model.Session[]::new));
        return id;
    }

    /**
     * Sets whether a request goes on from the state of an earlier one whose prompt it starts with.
     *
     * @param enabled {@code true}, the default, to reuse.
     */
    public void setPrefixReuseEnabled(boolean enabled) {
        prefixReuse = enabled;
    }

    @Override
    public int prefixLen(int requestId) {
        return (int) session(requestId)[0].length();
    }

    @Override
    public Tensor prefill(int requestId, int[] prompt, int prefixLen) {
        return prefillChunk(requestId, prompt, prefixLen, prompt.length);
    }

    @Override
    public Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
        Mistral5Model.Session[] s = session(requestId);
        if (s[0].length() != from) {
            throw new IllegalStateException("request " + requestId + " is at position " + s[0].length() + ", not " + from);
        }
        int mark = prompt.length - SNAPSHOT_GAP;
        return onRanks(rank -> {
            Tensor logits = null;
            for (int start = from; start < to; ) {
                int end = Math.min(to, start + CHUNK);
                if (start < mark && mark < end) {
                    end = mark;
                }
                try (Tensor hidden = replicas[rank].prefill(Arrays.copyOfRange(prompt, start, end), s[rank])) {
                    if (end == prompt.length) {
                        try (Tensor last = Aten.one("aten::narrow", hidden, 0L, hidden.size(0) - 1, 1L)) {
                            logits = replicas[rank].logits(last);
                        }
                    }
                }
                if (end == mark && prefixReuse) {
                    replicas[rank].snapshot(s[rank], Arrays.copyOf(prompt, mark));
                }
                start = end;
            }
            return logits;
        });
    }

    @Override
    public Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions) {
        Mistral5Model.Session[][] batch = new Mistral5Model.Session[requestIds.length][];
        for (int i = 0; i < requestIds.length; i++) {
            batch[i] = session(requestIds[i]);
            if (batch[i][0].length() != positions[i]) {
                throw new IllegalStateException("request " + requestIds[i] + " is at position " + batch[i][0].length()
                        + ", not " + positions[i]);
            }
        }
        boolean captured = prepareGraph(batch);
        return onRanks(rank -> {
            Mistral5Model.Session[] mine = new Mistral5Model.Session[batch.length];
            Arrays.setAll(mine, i -> batch[i][rank]);
            if (captured) {
                return replicas[rank].replay(lastTokens, mine);
            }
            try (Tensor hidden = replicas[rank].forward(lastTokens, mine)) {
                return replicas[rank].logits(hidden);
            }
        });
    }

    /** Whether the multi-token predictor is loaded, so that {@link #speculateStep} can be used. */
    public boolean hasDrafter() {
        return replicas[0].hasDrafter();
    }

    /** A request may decode plainly and draft again later, so the engine speculates only while few requests decode. */
    @Override
    public boolean speculationSwitchable() {
        return true;
    }

    @Override
    public boolean speculatesMinP() {
        return true;
    }

    @Override
    public int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions, int numDrafts,
                                 double temperature, double topp) {
        return speculateStep(requestIds, lastTokens, positions, numDrafts, temperature, topp, 0);
    }

    @Override
    public int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions, int numDrafts,
                                 double temperature, double topp, double minp) {
        Mistral5Model.Session[][] batch = new Mistral5Model.Session[requestIds.length][];
        for (int i = 0; i < requestIds.length; i++) {
            batch[i] = session(requestIds[i]);
            if (batch[i][0].length() != positions[i]) {
                throw new IllegalStateException("request " + requestIds[i] + " is at position " + batch[i][0].length()
                        + ", not " + positions[i]);
            }
            // a request that has decoded too long without drafting has no draft cache any more
            if (!replicas[0].canDraft(batch[i][0])) {
                throw new UnsupportedOperationException("request " + requestIds[i] + " cannot be drafted");
            }
        }
        int[][] accepted = new int[batch.length][];
        for (int i = 0; i < batch.length; i++) {
            accepted[i] = speculate(batch[i], lastTokens[i], Math.max(1, Math.min(numDrafts, DRAFTS)),
                    temperature, topp, minp);
        }
        return accepted;
    }

    /** One round for one request: draft, verify, keep what the target agrees with. */
    private int[] speculate(Mistral5Model.Session[] s, int token, int depth, double temperature, double topp,
                            double minp) {
        if (s[0].length() + depth + 1 > maxSeqLen) {
            depth = (int) Math.max(0, maxSeqLen - s[0].length() - 1);
        }
        int width = depth;
        var barrier = group == null ? null : new CyclicBarrier(workers.length);
        boolean graph = !graphsFailed && onEveryRank(barrier,
                rank -> replicas[rank].prepareSpeculation(s[rank], width, barrier));
        int[] drafts = onAllRanks(rank -> replicas[rank].draft(token, s[rank], width, graph)).get(0);
        int[] tokens = new int[depth + 1];
        tokens[0] = token;
        System.arraycopy(drafts, 0, tokens, 1, depth);
        // the target samples; a draft is kept while it is what was sampled, which leaves the distribution unchanged
        int[] sampled;
        try (Tensor logits = onRanks(rank -> replicas[rank].verify(tokens, s[rank], graph))) {
            sampled = Sampling.sampleTokenIds(logits, temperature, topp, minp);
        }
        int hits = 0;
        while (hits < depth && sampled[hits] == drafts[hits]) {
            hits++;
        }
        int kept = hits + 1;
        onAllRanks(rank -> {
            try {
                replicas[rank].accept(tokens, kept, s[rank], graph);
            } catch (Exception e) {
                throw new IllegalStateException("could not take back the rejected drafts on rank " + rank, e);
            }
            return null;
        });
        return Arrays.copyOf(sampled, kept);
    }

    /**
     * Readies the decode graph of a batch on every rank.
     */
    private boolean prepareGraph(Mistral5Model.Session[][] batch) {
        boolean empty = Arrays.stream(batch).anyMatch(s -> s[0].length() == 0);
        if (graphsFailed || empty || !replicas[0].supportsGraph() || !worthCapturing(batch)) {
            return false;
        }
        var barrier = group == null ? null : new CyclicBarrier(workers.length);
        return onEveryRank(barrier, rank -> {
            Mistral5Model.Session[] mine = new Mistral5Model.Session[batch.length];
            Arrays.setAll(mine, i -> batch[i][rank]);
            replicas[rank].prepareGraph(mine, barrier);
            return true;
        });
    }

    /** Whether the batch has a graph already, or should get one now. All ranks share the answer. */
    private boolean worthCapturing(Mistral5Model.Session[][] batch) {
        Mistral5Model.Session[] first = Arrays.stream(batch).map(s -> s[0]).toArray(Mistral5Model.Session[]::new);
        Set<Mistral5Model.Session> sessions = Set.of(first);
        repeats = sessions.equals(composition) ? repeats + 1 : 1;
        composition = sessions;
        return batch.length == 1 || repeats >= CAPTURE_AFTER || replicas[0].hasGraph(first);
    }

    /** Readies graphs on one rank; {@code false} if the step is not one that runs on graphs. */
    private interface Preparation {
        boolean prepare(int rank) throws Exception;
    }

    /**
     * Runs a preparation of graphs on every rank. All ranks must take the same path, or the collectives of those that
     * replay would wait for those that do not: one capture failure turns graphs off for this model.
     */
    private boolean onEveryRank(CyclicBarrier barrier, Preparation preparation) {
        AtomicBoolean failed = new AtomicBoolean();
        boolean ready = !onAllRanks(rank -> {
            try {
                return preparation.prepare(rank);
            } catch (Mistral5Graph.CaptureFailure e) {
                logger.warn("Mistral 5 graph capture failed on rank {}; decoding without graphs", rank, e);
                failed.set(true);
                return false;
            } catch (Exception e) {
                breakBarrier(barrier);
                throw new IllegalStateException("could not prepare the graphs on rank " + rank, e);
            }
        }).contains(false);
        if (failed.get()) {
            graphsFailed = true;
        }
        return ready;
    }

    /** Breaks the barrier for good, so that no rank, waiting or still to come, waits for a failed one. */
    private static void breakBarrier(CyclicBarrier barrier) {
        if (barrier != null) {
            try {
                barrier.await(0, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.BrokenBarrierException | TimeoutException e) {
                // breaking it was the point
            }
        }
    }

    @Override
    public void finish(int requestId, int[] sequenceTokens) {
        evict(requestId);
    }

    @Override
    public void evict(int requestId) {
        Mistral5Model.Session[] s = sessions.remove(requestId);
        // a broken model frees its sessions when it is closed
        if (s != null && broken == null) {
            onAllRanks(rank -> {
                s[rank].close();
                return null;
            });
        }
    }

    @Override
    public void close() {
        for (int id : List.copyOf(sessions.keySet())) {
            evict(id);
        }
        // stuck rank threads would never run this; their memory goes with the process
        runOnAllRanks(rank -> {
            try {
                replicas[rank].close();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return null;
        });
        for (ExecutorService w : workers) {
            w.shutdownNow();
        }
        if (group != null) {
            group.close();
        }
    }
}
