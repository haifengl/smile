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
            return logits.reshape(1, logits.size(0));
        }
    }

    @Override
    public Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions) {
        try (var guard = Tensor.noGradGuard()) {
            Tensor[] rows = new Tensor[requestIds.length];
            for (int i = 0; i < rows.length; i++) {
                Qwen4Model.Session s = session(requestIds[i]);
                if (s.position() != positions[i]) {
                    throw new IllegalStateException("request " + requestIds[i] + " is at position " + s.position() + ", not " + positions[i]);
                }
                Tensor logits = model.forward(s, new int[]{lastTokens[i]});
                rows[i] = logits.reshape(1, logits.size(0));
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
    }

    /** Frees the model. */
    public void close() {
        for (Integer id : new ArrayList<>(sessions.keySet())) {
            evict(id);
        }
        model.close();
    }
}
