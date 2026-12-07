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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.ChatCompletion;
import smile.llm.ChatOptions;
import smile.llm.FinishReason;
import smile.llm.GenerationListener;
import smile.llm.LanguageModel;
import smile.llm.Message;
import smile.llm.cache.KvCachePool;
import smile.llm.engine.ModelExecutor;
import smile.llm.engine.Sampling;

/**
 * Qwen4-35B-A3B served from one GPU: the {@link LanguageModel} and the {@link ModelExecutor} of the continuous-batching
 * engine. Every request owns a {@link Qwen4Model.Session}; a decode step runs the requests of the batch one after the other.
 *
 * @author Haifeng Li
 */
public final class Qwen4 implements LanguageModel, ModelExecutor {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(Qwen4.class);

    private final String name;
    private final Qwen4Model model;
    private final Qwen4Tokenizer tokenizer;
    private final int maxSeqLen;
    private final Map<Integer, Qwen4Model.Session> sessions = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private final Qwen4PrefixCache prefixCache;
    private final int prefixMinTokens = Integer.getInteger("smile.qwen4.prefix.min.tokens", 512);
    private final Map<Integer, Qwen4PrefixCache.Entry> prefixMatches = new ConcurrentHashMap<>();
    /** The vision features of a request with images, until it ends. */
    private final Map<Integer, Tensor> features = new ConcurrentHashMap<>();

    private Qwen4(String name, Qwen4Model model, Qwen4Tokenizer tokenizer, int maxSeqLen) {
        this.name = name;
        this.model = model;
        this.tokenizer = tokenizer;
        this.maxSeqLen = maxSeqLen;
        long mb = Long.getLong("smile.qwen4.prefix.cache.mb", 4096L);
        this.prefixCache = mb > 0 ? new Qwen4PrefixCache(mb << 20, e -> e.snapshot.close()) : null;
    }

    /**
     * Loads a Qwen4 checkpoint onto one GPU.
     *
     * @param checkpointDir the checkpoint directory.
     * @param layers        layers to load (0 = all).
     * @param maxSeqLen     the longest sequence to serve (0 = the model's).
     * @param device        the CUDA device index.
     * @return the model.
     * @throws IOException if the checkpoint cannot be read.
     */
    public static Qwen4 build(String checkpointDir, int layers, int maxSeqLen, byte device) throws IOException {
        Qwen4Model m = Qwen4Model.load(checkpointDir, layers, device);
        int max = maxSeqLen > 0 ? Math.min(maxSeqLen, m.args().maxSeqLen()) : m.args().maxSeqLen();
        logger.info("Qwen4 loaded on cuda:{} ({} layers), max sequence length {}", device, m.args().numLayers(), max);
        return new Qwen4(java.nio.file.Path.of(checkpointDir).getFileName().toString(), m, Qwen4Tokenizer.of(checkpointDir), max);
    }

    private Qwen4Model.Session session(int requestId) {
        Qwen4Model.Session s = sessions.get(requestId);
        if (s == null) {
            throw new IllegalArgumentException("unknown request " + requestId);
        }
        return s;
    }

    // ------------------------------------------------------------------ LanguageModel

    @Override
    public String family() {
        return "qwen4";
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
        if (dialog == null || dialog.length == 0) {
            throw new IllegalArgumentException("No messages provided.");
        }
        return tokenizer.encodeDialog(Arrays.asList(dialog), options);
    }

    @Override
    public ChatCompletion generate(int[] prompt, int maxGenLen, double temperature, double topp, boolean logprobs,
                                   long seed, GenerationListener listener, BooleanSupplier cancelRequested) {
        if (prompt == null || prompt.length == 0) {
            throw new IllegalArgumentException("prompt must not be empty");
        }
        if (logprobs) {
            throw new UnsupportedOperationException("logprobs are not supported");
        }
        int promptLen = prompt.length;
        if (promptLen > maxSeqLen) {
            throw new IllegalArgumentException("The prompt length is greater than max_seq_len");
        }
        int maxGen = Math.max(0, Math.min(maxGenLen, maxSeqLen - promptLen));
        int id = bind(prompt, promptLen + maxGen);
        List<Integer> out = new ArrayList<>();
        boolean stopped = false;
        try (var guard = Tensor.noGradGuard()) {
            if (listener != null) {
                listener.onInputTokens(promptLen);
                listener.onCachedInputTokens(0);
            }
            Set<Integer> stops = new HashSet<>();
            for (int s : stopTokens()) {
                stops.add(s);
            }
            if (maxGen > 0) {
                int next = sample(prefill(id, prompt, 0), temperature, topp);
                int pos = promptLen;
                while (true) {
                    if (cancelRequested != null && cancelRequested.getAsBoolean()) {
                        throw new java.util.concurrent.CancellationException("generation cancelled");
                    }
                    if (stops.contains(next)) {
                        stopped = true;
                        break;
                    }
                    out.add(next);
                    if (out.size() >= maxGen) {
                        break;
                    }
                    next = sample(decodeStep(new int[]{id}, new int[]{next}, new int[]{pos++}), temperature, topp);
                }
            }
            int[] completion = out.stream().mapToInt(Integer::intValue).toArray();
            if (listener != null) {
                listener.onGeneratedTokens(completion.length);
                if (completion.length > 0) {
                    listener.onText(safeDecode(completion));
                }
            }
            return new ChatCompletion(name, safeDecode(completion), prompt, completion,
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

    private String safeDecode(int[] tokens) {
        try {
            return tokenizer.base().tryDecode(tokens, true);
        } catch (Exception e) {
            return tokenizer.decode(tokens);
        }
    }

    // ------------------------------------------------------------------ ModelExecutor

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
        return tokenizer.base().tryDecode(tokens, skipSpecial);
    }

    @Override
    public int bind(int[] prompt, int totalCapacity) {
        if (totalCapacity > maxSeqLen) {
            throw new IllegalArgumentException("capacity " + totalCapacity + " exceeds max_seq_len " + maxSeqLen);
        }
        int id = nextId.getAndIncrement();
        sessions.put(id, model.newSession(Math.min(totalCapacity + 8, (prompt == null ? 0 : prompt.length) + 2048)));   // grows on demand
        if (prefixCache != null && prompt != null) {
            Qwen4PrefixCache.Entry hit = prefixCache.acquire(prompt);
            if (hit != null) {
                prefixMatches.put(id, hit);
            }
        }
        return id;
    }

    @Override
    public int prefixLen(int requestId) {
        Qwen4PrefixCache.Entry hit = prefixMatches.get(requestId);
        return hit == null ? 0 : hit.position();
    }

    @Override
    public void warmPrefix(int requestId, int[] prompt, int prefixLen) {
        Qwen4PrefixCache.Entry hit = prefixMatches.remove(requestId);
        if (hit == null) {
            if (prefixLen != 0) {
                throw new IllegalStateException("request " + requestId + " has no prefix snapshot for " + prefixLen + " tokens");
            }
            return;
        }
        try {
            if (hit.position() != prefixLen) {
                throw new IllegalStateException("prefix snapshot at " + hit.position() + " cannot serve a restart at " + prefixLen);
            }
            try (var guard = Tensor.noGradGuard()) {
                model.restore(hit.snapshot, session(requestId));
            }
            logger.info("Qwen4 prefix reuse: request {} resumes at token {} of {}", requestId, prefixLen, prompt.length);
        } finally {
            prefixCache.unpin(hit);
        }
    }

    @Override
    public Tensor prefill(int requestId, int[] prompt, int prefixLen) {
        return prefillChunk(requestId, prompt, prefixLen, prompt.length);
    }

    /** Positions inside {@code (from, to]} at which the state is worth keeping: the prompt without its last token, and powers of two. */
    private List<Integer> snapshotCuts(int[] prompt, int from, int to) {
        List<Integer> cuts = new ArrayList<>();
        if (prefixCache == null) {
            return cuts;
        }
        int limit = prompt.length - 1;
        for (int p = Math.max(from + 1, prefixMinTokens); p <= Math.min(to, limit); p++) {
            boolean wanted = p == limit || (p >= 4096 && Integer.bitCount(p) == 1);
            if (wanted && !prefixCache.has(prompt, p)) {
                cuts.add(p);
            }
            if (p >= 4096 && p < limit) {
                p = Math.min(Integer.highestOneBit(p) << 1, limit) - 1;       // skip to the next power of two
            }
        }
        return cuts;
    }

    @Override
    public Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
        Qwen4Model.Session s = session(requestId);
        if (s.position() != from) {
            throw new IllegalStateException("request " + requestId + " is at position " + s.position() + ", not " + from);
        }
        try (var guard = Tensor.noGradGuard()) {
            List<Integer> cuts = snapshotCuts(prompt, from, to);
            List<Integer> ends = new ArrayList<>(cuts);
            if (ends.isEmpty() || ends.get(ends.size() - 1) != to) {
                ends.add(to);
            }
            Tensor logits = null;
            int start = from;
            for (int end : ends) {
                if (logits != null) {
                    logits.close();
                }
                logits = model.forward(s, Arrays.copyOfRange(prompt, start, end));         // [vocab]
                start = end;
                if (cuts.contains(end)) {
                    prefixCache.put(new Qwen4PrefixCache.Entry(Arrays.copyOf(prompt, end), model.snapshot(s)));
                }
            }
            if (to < prompt.length) {
                logits.close();
                return Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float), 1);
            }
            Tensor row = logits.reshape(1, logits.size(0));
            logits.close();                       // the view keeps the storage
            return row;
        }
    }

    /**
     * Whether the checkpoint has a vision tower.
     *
     * @return {@code true} when images can be answered.
     */
    public boolean isMultimodal() {
        return model.vision() != null;
    }

    /**
     * Prepares a prompt with images: the chat encoding, the placeholder runs, the rotary positions of the three axes and the
     * preprocessed images.
     *
     * @param dialog  the messages.
     * @param options chat options.
     * @return the prompt.
     * @throws IOException if an image cannot be read.
     */
    public Qwen4Multimodal processMultimodal(Message[] dialog, ChatOptions options) throws IOException {
        Qwen4Vision vision = model.vision();
        if (vision == null) {
            throw new IllegalArgumentException("this Qwen4 checkpoint has no vision weights");
        }
        List<Qwen4Vision.Image> images = new ArrayList<>();
        for (Message m : dialog) {
            for (var part : m.parts()) {
                if (part instanceof smile.llm.ImageUrlPart image) {
                    images.add(vision.preprocess(image.url()));
                } else if (part instanceof smile.llm.VideoUrlPart video) {
                    images.add(vision.prepareVideo(video.url(), video.fps()));
                } else if (part instanceof smile.llm.AudioUrlPart) {
                    throw new IllegalArgumentException("Qwen4 does not accept audio input");
                }
            }
        }
        int[] raw = tokenizer.encodeDialog(Arrays.asList(dialog), options);
        int padId = tokenizer.base().specialToken("<|image_pad|>");
        int videoPadId = tokenizer.base().specialToken("<|video_pad|>");
        int startId = tokenizer.base().specialToken("<|vision_start|>");
        int endId = tokenizer.base().specialToken("<|vision_end|>");
        List<Integer> ids = new ArrayList<>();
        List<Integer> kinds = new ArrayList<>();                // 0 text, 1 image, 2 video token
        List<int[]> frameGrids = new ArrayList<>();             // one grid {1, h, w} per frame run of a clip
        int next = 0;
        for (int id : raw) {
            if (id == padId || id == videoPadId) {
                if (next >= images.size()) {
                    throw new IllegalArgumentException("more media placeholders than media");
                }
                Qwen4Vision.Image media = images.get(next++);
                if ((id == videoPadId) != media.video()) {
                    throw new IllegalArgumentException("a " + (media.video() ? "video" : "image") + " does not match its placeholder");
                }
                if (!media.video()) {
                    for (int i = 0; i < media.tokens(); i++) {
                        ids.add(padId);
                        kinds.add(1);
                    }
                } else {
                    // per group of frames: <t seconds><|vision_start|> pads <|vision_end|> (the template's own start and end wrap them all)
                    int perFrame = media.tokens() / media.grid()[0];
                    for (int g = 0; g < media.grid()[0]; g++) {
                        String stamp = "<" + new java.math.BigDecimal(media.times()[g]).setScale(1, java.math.RoundingMode.HALF_EVEN).toPlainString() + " seconds>";
                        for (int t : tokenizer.base().encode(stamp, false, false)) {
                            ids.add(t);
                            kinds.add(0);
                        }
                        ids.add(startId);
                        kinds.add(0);
                        for (int i = 0; i < perFrame; i++) {
                            ids.add(videoPadId);
                            kinds.add(2);
                        }
                        frameGrids.add(new int[]{1, media.grid()[1], media.grid()[2]});
                        ids.add(endId);
                        kinds.add(0);
                    }
                }
            } else {
                ids.add(id);
                kinds.add(0);
            }
        }
        if (next != images.size()) {
            throw new IllegalArgumentException("the prompt has " + next + " media placeholders for " + images.size() + " media");
        }
        int[] expanded = ids.stream().mapToInt(Integer::intValue).toArray();
        int[] types = kinds.stream().mapToInt(Integer::intValue).toArray();
        int[][] grids = images.stream().filter(m -> !m.video()).map(Qwen4Vision.Image::grid).toArray(int[][]::new);
        var mrope = smile.llm.model.qwen.InterleavedMRope.getRopeIndex(types, grids, frameGrids.toArray(new int[0][]), 2);
        float[][] rope = new float[3][expanded.length];
        for (int i = 0; i < expanded.length; i++) {
            rope[0][i] = mrope.t()[i];
            rope[1][i] = mrope.h()[i];
            rope[2][i] = mrope.w()[i];
        }
        return new Qwen4Multimodal(expanded, rope, mrope.ropeDelta(), images, padId, videoPadId);
    }

    @Override
    public boolean supportsMultimodalPrefixReuse() {
        return prefixCache != null;
    }

    @Override
    public Tensor prefillMultimodal(int requestId, smile.llm.engine.MultimodalPrompt prompt, int from, int to) {
        if (!(prompt instanceof Qwen4Multimodal mm)) {
            throw new IllegalArgumentException("not a Qwen4 prompt");
        }
        Qwen4Model.Session s = session(requestId);
        if (s.position() != from) {
            throw new IllegalStateException("request " + requestId + " is at position " + s.position() + ", not " + from);
        }
        int[] ids = mm.inputIds();
        int[] key = mm.cacheKey();
        try (var guard = Tensor.noGradGuard()) {
            model.setRope(s, mm.rope, mm.ropeDelta);
            Tensor all = features.get(requestId);
            if (all == null) {
                boolean needed = false;                      // a resumed request may have no image left to encode
                for (int i = from; i < ids.length && !needed; i++) {
                    needed = mm.isPad(ids[i]);
                }
                if (needed) {
                    List<Tensor> parts = new ArrayList<>();
                    for (Qwen4Vision.Image image : mm.images) {
                        Tensor f = model.vision().encode(image);
                        f.detachFromScopes();
                        parts.add(f);
                    }
                    all = parts.size() == 1 ? parts.get(0) : smile.torch.Aten.one("aten::cat", parts.toArray(new Tensor[0]), 0L);
                    all.detachFromScopes();
                    features.put(requestId, all);
                }
            }
            List<Integer> cuts = snapshotCuts(key, from, to);
            List<Integer> ends = new ArrayList<>(cuts);
            if (ends.isEmpty() || ends.get(ends.size() - 1) != to) {
                ends.add(to);
            }
            int before = 0;
            for (int i = 0; i < from; i++) {
                before += mm.isPad(ids[i]) ? 1 : 0;
            }
            Tensor logits = null;
            int start = from;
            for (int end : ends) {
                if (logits != null) {
                    logits.close();
                }
                List<Integer> rows = new ArrayList<>();
                for (int i = start; i < end; i++) {
                    if (mm.isPad(ids[i])) {
                        rows.add(i - start);
                    }
                }
                Tensor chunk = rows.isEmpty() ? null : narrowRows(all, before, rows.size());
                before += rows.size();
                logits = model.forward(s, Arrays.copyOfRange(ids, start, end), rows.stream().mapToInt(Integer::intValue).toArray(), chunk);
                start = end;
                if (cuts.contains(end)) {
                    prefixCache.put(new Qwen4PrefixCache.Entry(Arrays.copyOf(key, end), model.snapshot(s)));
                }
            }
            if (to < ids.length) {
                logits.close();
                return Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float), 1);
            }
            Tensor row = logits.reshape(1, logits.size(0));
            logits.close();                       // the view keeps the storage
            return row;
        }
    }

    private static Tensor narrowRows(Tensor all, int start, int n) {
        return smile.torch.Aten.one("aten::narrow", all, 0L, (long) start, (long) n);
    }

    @Override
    public boolean promptOpensReasoning(smile.llm.ChatOptions options) {
        smile.llm.ChatOptions opts = options == null ? smile.llm.ChatOptions.NONE : options;
        Boolean enable = smile.llm.ChatOptions.THINKING_ENABLED.equals(opts.thinkingMode()) ? Boolean.TRUE
                : smile.llm.ChatOptions.THINKING_DISABLED.equals(opts.thinkingMode()) ? Boolean.FALSE : null;
        return !"off".equals(smile.llm.template.Qwen4ChatEncoder.effectiveEffort(enable, opts.reasoningEffort()));
    }

    /**
     * Whether the checkpoint's multi-token predictor is loaded ({@code SMILE_QWEN4_MTP=0} leaves it out).
     *
     * @return {@code true} when requests can be flagged speculative.
     */
    public boolean hasPredictor() {
        return model.hasPredictor();
    }

    /**
     * A request moves between speculative rounds and plain (batched) steps at any tick: a plain step ends its use of the
     * predictor, and a request that cannot speculate any more takes one plain token per round.
     */
    @Override
    public boolean speculationSwitchable() {
        return true;
    }

    @Override
    public int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions, int numDrafts, double temperature, double topp) {
        if (!model.hasPredictor()) {
            throw new UnsupportedOperationException("this Qwen4 build has no multi-token predictor");
        }
        int k = Math.max(1, Math.min(numDrafts, 4));
        int[][] out = new int[requestIds.length][];
        try (var guard = Tensor.noGradGuard()) {
            for (int i = 0; i < out.length; i++) {
                Qwen4Model.Session s = session(requestIds[i]);
                if (s.position() != positions[i]) {
                    throw new IllegalStateException("request " + requestIds[i] + " is at position " + s.position() + ", not " + positions[i]);
                }
                if (model.canSpeculate(s)) {
                    out[i] = model.speculate(s, lastTokens[i], k, temperature, topp);
                } else {
                    // the predictor has not seen the whole request (a prefix hit, an image, a plain step): one plain token
                    try (Tensor flat = model.forward(s, new int[]{lastTokens[i]});
                         Tensor logits = flat.reshape(1, flat.size(0))) {
                        int token;
                        if (temperature <= 0) {
                            token = smile.llm.engine.Sampling.sampleGreedyTokenId(logits);
                        } else {
                            try (Tensor next = smile.llm.engine.Sampling.sampleNext(logits, temperature, topp);
                                 Tensor cpu = next.to(smile.deep.tensor.Device.CPU())) {
                                token = (int) cpu.longArray()[0];
                            }
                        }
                        out[i] = new int[]{token};
                    }
                }
            }
        }
        return out;
    }

    @Override
    public Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions) {
        try (var guard = Tensor.noGradGuard()) {
            Qwen4Model.Session[] ss = new Qwen4Model.Session[requestIds.length];
            for (int i = 0; i < ss.length; i++) {
                ss[i] = session(requestIds[i]);
                if (ss[i].position() != positions[i]) {
                    throw new IllegalStateException("request " + requestIds[i] + " is at position " + ss[i].position() + ", not " + positions[i]);
                }
            }
            Tensor[] rows = model.decodeBatch(ss, lastTokens);
            for (int i = 0; i < rows.length; i++) {
                Tensor flat = rows[i];
                rows[i] = flat.reshape(1, flat.size(0));
                flat.close();                      // the view keeps the storage
            }
            if (rows.length == 1) {
                return rows[0];
            }
            Tensor all = Tensor.vstack(rows);
            for (Tensor r : rows) {
                r.close();
            }
            return all;
        }
    }

    @Override
    public void finish(int requestId, int[] sequenceTokens) {
        evict(requestId);
    }

    @Override
    public void evict(int requestId) {
        Qwen4PrefixCache.Entry hit = prefixMatches.remove(requestId);
        if (hit != null) {
            prefixCache.unpin(hit);
        }
        Qwen4Model.Session s = sessions.remove(requestId);
        if (s != null) {
            s.close();
        }
        Tensor f = features.remove(requestId);
        if (f != null) {
            f.close();
        }
        trimDeviceCache();
    }

    /** Memory the allocator may hold beyond what is allocated before it is returned to the driver (graph pools of finished requests). */
    private static final long TRIM_BYTES = Long.getLong("smile.qwen4.trim.mb", 1536L) << 20;

    /**
     * Returns the allocator's cached blocks to the driver when they exceed {@link #TRIM_BYTES}: the private pools of the CUDA graphs
     * of finished requests and of replaced batch graphs sit in the cache, and without this the cache grows with every new
     * combination of requests until the device is full.
     */
    private void trimDeviceCache() {
        try {
            var device = Qx.device();
            if (!device.isCUDA()) {
                return;
            }
            long[] st = smile.torch.Native.cudaAllocatorStats(device.index());
            if (st[1] - st[0] > TRIM_BYTES) {
                device.emptyCache();
            }
        } catch (RuntimeException e) {
            logger.debug("device cache trim skipped: {}", e.toString());
        }
    }

    /** Frees the model. */
    public void close() {
        for (Integer id : new ArrayList<>(sessions.keySet())) {
            evict(id);
        }
        model.close();
    }
}
