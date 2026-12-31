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
package smile.llm.engine;

import smile.deep.tensor.Tensor;
import smile.llm.LanguageModel;
import smile.llm.cache.KvCachePool;

/**
 * Low-level execution surface used by {@link InferenceEngine}.
 *
 * <p>Continuous batching uses {@link #bind}/{@link #prefill}/{@link #decodeStep}
 * instead of monolithic {@link LanguageModel#generate}. Offline callers may
 * still use {@link LanguageModel#generate}.
 *
 * @author Haifeng Li
 */
public interface ModelExecutor {
    /**
     * Returns the underlying language-model façade.
     *
     * @return language model.
     */
    LanguageModel model();

    /**
     * Primary KV cache pool (rank 0 for TP). May be {@code null} only for
     * models without full-attention layers.
     *
     * @return KV cache pool, or {@code null}.
     */
    KvCachePool kvCachePool();

    /**
     * Returns the pad token id.
     *
     * @return pad token id.
     */
    int padToken();

    /**
     * Returns stop / EOS token ids.
     *
     * @return stop token ids.
     */
    int[] stopTokens();

    /**
     * Decodes token ids to UTF-8 text.
     *
     * @param tokens token ids.
     * @return decoded text.
     */
    String decode(int[] tokens);

    /**
     * Attempts a streaming decode; returns empty on incomplete UTF-8.
     *
     * @param tokens      token ids.
     * @param skipSpecial whether to skip special tokens.
     * @return decoded text, or empty on incomplete UTF-8.
     * @throws java.nio.charset.CharacterCodingException when the sequence is incomplete.
     */
    String tryDecode(int[] tokens, boolean skipSpecial)
            throws java.nio.charset.CharacterCodingException;

    /**
     * When {@code false}, {@link InferenceEngine} uses serial
     * {@link LanguageModel#generate} (test stubs without tensors / KV).
     *
     * @return {@code true} when bind/prefill/decodeStep are supported.
     */
    default boolean supportsStepApi() {
        return true;
    }

    /**
     * Binds one request into the KV pool (multi-request safe).
     *
     * @param prompt        prompt token ids.
     * @param totalCapacity desired slots (prompt + generation).
     * @return request id ({@code > 0}).
     */
    int bind(int[] prompt, int totalCapacity);

    /**
     * Page-aligned matched prefix length for a bound request.
     *
     * @param requestId id from {@link #bind}.
     * @return prefix length ({@code >= 0}).
     */
    int prefixLen(int requestId);

    /**
     * Actual capacity (in token slots) reserved for a bound request, or
     * {@code desiredCapacity} when the executor does not report per-request
     * KV pool capacity.
     *
     * @param requestId       id from {@link #bind}.
     * @param desiredCapacity capacity requested at {@link #bind}.
     * @return bound capacity in token slots.
     */
    default int boundCapacity(int requestId, int desiredCapacity) {
        KvCachePool pool = kvCachePool();
        if (pool != null) {
            int cap = pool.requestCapacity(requestId);
            if (cap > 0) {
                return Math.min(desiredCapacity, cap);
            }
        }
        return desiredCapacity;
    }

    /**
     * Prefills the unbound suffix of a prompt (activates this request alone).
     *
     * @param requestId request id.
     * @param prompt    full prompt tokens.
     * @param prefixLen cached prefix to skip (from {@link #prefixLen}).
     * @return last-position logits shaped {@code [1, vocab]} (caller owns).
     */
    Tensor prefill(int requestId, int[] prompt, int prefixLen);

    /**
     * Prefills {@code prompt[from, to)} (chunked Continuous Batching).
     * Returns last-token logits only when {@code to == prompt.length}.
     *
     * @param requestId request id.
     * @param prompt    full prompt tokens.
     * @param from      inclusive start position in the prompt.
     * @param to        exclusive end position.
     * @return logits {@code [1, vocab]} when the prompt is fully prefilled;
     *         otherwise {@code null}.
     */
    default Tensor prefillChunk(int requestId, int[] prompt, int from, int to) {
        if (to < prompt.length) {
            throw new UnsupportedOperationException(
                    "chunked prefill not supported; override prefillChunk");
        }
        return prefill(requestId, prompt, from);
    }

    /**
     * Whether {@link #speculateStep} may be asked for more drafts than a request has tokens left (the extra tokens
     * are dropped by the engine). Lets a request near its end stay in the batched round instead of speculating alone.
     *
     * @return {@code true} if speculation may overshoot the remaining token budget.
     */
    default boolean speculationMayOvershoot() {
        return false;
    }

    /**
     * Whether a request can switch between speculative rounds and plain decode steps at any tick without losing its
     * draft state (the executor keeps its draft model in sync through plain steps). The engine then decides per tick
     * whether to speculate (while at most {@code maxSpeculativeConcurrency} speculative requests are decoding)
     * instead of giving the first arrivals a sticky speculation slot.
     *
     * @return {@code true} if speculation can be switched on and off per tick.
     */
    default boolean speculationSwitchable() {
        return false;
    }

    /**
     * Whether {@link #prefillBatch} processes several prompts in one pass (cheaper than one {@link #prefill} each).
     * The engine only batches whole prompts that start at position 0.
     *
     * @return {@code true} if batched prefill is supported.
     */
    default boolean supportsBatchedPrefill() {
        return false;
    }

    /**
     * Prefills several complete prompts (each from position 0) together.
     *
     * @param requestIds request ids.
     * @param prompts    the prompts, one per request.
     * @return last-position logits {@code [1, vocab]} per request (caller owns each).
     */
    default Tensor[] prefillBatch(int[] requestIds, int[][] prompts) {
        Tensor[] out = new Tensor[requestIds.length];
        for (int i = 0; i < out.length; i++) {
            out[i] = prefill(requestIds[i], prompts[i], 0);
        }
        return out;
    }

    /**
     * After a radix KV prefix hit of length {@code prefixLen}, restores any
     * non-KV state required before suffix prefill may start at {@code prefixLen}.
     *
     * <p>Default is a no-op (pure Transformer KV reuse). Hybrid models that
     * keep DeltaNet (or similar) state must replay or restore that state here
     * when prefix reuse is enabled.
     *
     * @param requestId request id from {@link #bind}.
     * @param prompt    full prompt tokens.
     * @param prefixLen page-aligned matched prefix ({@code >= 0}).
     */
    default void warmPrefix(int requestId, int[] prompt, int prefixLen) {
        // no-op
    }

    /**
     * Whether multimodal prompts take part in prefix reuse: the engine then binds and resumes them by
     * {@link MultimodalPrompt#cacheKey()} and starts {@link #prefillMultimodal} at the matched position. Off by default
     * (vision embeds + mRoPE state cannot be rebuilt from ids).
     *
     * @return {@code true} if multimodal prefixes can be reused.
     */
    default boolean supportsMultimodalPrefixReuse() {
        return false;
    }

    /**
     * Prefills a multimodal prompt using vision embeds + interleaved mRoPE.
     * Default throws; Qwen and MiniMax override.
     *
     * @param requestId request id.
     * @param multimodal preprocess result.
     * @param from      inclusive start (normally 0; prefix reuse disabled for VL).
     * @param to        exclusive end.
     * @return logits when {@code to == inputIds.length}, else null.
     */
    default Tensor prefillMultimodal(int requestId,
                                     MultimodalPrompt multimodal,
                                     int from, int to) {
        throw new UnsupportedOperationException("multimodal prefill not supported");
    }

    /**
     * One decode step for an active set (same or mixed positions; engine may
     * cohort by position). Tokens are {@code [B]} last tokens; positions are
     * the write index for each row.
     *
     * @param requestIds active KV request ids (order = batch).
     * @param lastTokens token id per request.
     * @param positions  absolute position per request.
     * @return logits {@code [B, vocab]} (caller owns).
     */
    Tensor decodeStep(int[] requestIds, int[] lastTokens, int[] positions);

    /**
     * Whether speculative rounds can apply a min-p threshold. The engine does not speculate a sampled request that
     * sets one for an executor that cannot.
     *
     * @return {@code false} unless overridden.
     */
    default boolean speculatesMinP() {
        return false;
    }

    /**
     * A speculative round for requests that share a min-p threshold.
     *
     * @param requestIds  the requests.
     * @param lastTokens  their last tokens.
     * @param positions   the positions of those.
     * @param numDrafts   drafts per request.
     * @param temperature sampling temperature (verify).
     * @param topp        nucleus top-p (verify).
     * @param minp        min-p threshold (verify); {@code 0} is off.
     * @return the accepted tokens of each request.
     */
    default int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions,
                                  int numDrafts, double temperature, double topp, double minp) {
        if (minp > 0 && temperature > 0) {
            throw new UnsupportedOperationException("speculation with min-p");
        }
        return speculateStep(requestIds, lastTokens, positions, numDrafts, temperature, topp);
    }

    /**
     * One speculative MTP round for a uniform draft depth.
     *
     * <p>Default throws; Qwen overrides when MTP weights are loaded.
     *
     * @param requestIds   active KV request ids (order = batch).
     * @param lastTokens   last committed token per request.
     * @param positions    absolute position of {@code lastTokens[i]} (write of next is {@code +1}).
     * @param numDrafts    draft depth (same for every request in this call).
     * @param temperature  sampling temperature (verify).
     * @param topp         nucleus top-p (verify).
     * @return accepted token ids per request (each length {@code >= 1}; caller owns arrays).
     */
    default int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions,
                                  int numDrafts, double temperature, double topp) {
        throw new UnsupportedOperationException("speculative decoding not supported");
    }

    /**
     * Same as {@link #speculateStep(int[], int[], int[], int, double, double)} with per-request
     * sampling parameters, so a cohort whose requests sample differently is still verified in one
     * batched forward. The default delegates to the scalar overload when every request shares the
     * same parameters and otherwise runs the requests one at a time.
     *
     * @param requestIds   active KV request ids (order = batch).
     * @param lastTokens   last committed token per request.
     * @param positions    absolute position of {@code lastTokens[i]} (write of next is {@code +1}).
     * @param numDrafts    draft depth (same for every request in this call).
     * @param temperatures per-request sampling temperature (verify).
     * @param topps        per-request nucleus top-p (verify).
     * @return accepted token ids per request (each length {@code >= 1}; caller owns arrays).
     */
    default int[][] speculateStep(int[] requestIds, int[] lastTokens, int[] positions,
                                  int numDrafts, double[] temperatures, double[] topps) {
        boolean uniform = true;
        for (int i = 1; i < requestIds.length; i++) {
            if (temperatures[i] != temperatures[0] || topps[i] != topps[0]) {
                uniform = false;
                break;
            }
        }
        if (uniform) {
            return speculateStep(requestIds, lastTokens, positions, numDrafts, temperatures[0], topps[0]);
        }
        int[][] out = new int[requestIds.length][];
        for (int i = 0; i < requestIds.length; i++) {
            out[i] = speculateStep(new int[]{requestIds[i]}, new int[]{lastTokens[i]},
                    new int[]{positions[i]}, numDrafts, temperatures[i], topps[i])[0];
        }
        return out;
    }

    /**
     * Advances pending decode-graph prefetch when the scheduler is idle but KV
     * remains bound (e.g. between continuous-batching waves).
     */
    default void idleDecodeGraphPrefetch() {}

    /**
     * Inserts into the radix tree (when enabled) and unbinds the request.
     *
     * @param requestId      request id.
     * @param sequenceTokens prompt + completion (no pad).
     */
    void finish(int requestId, int[] sequenceTokens);

    /**
     * Instant Eviction without radix insert.
     *
     * @param requestId request id.
     */
    void evict(int requestId);

    /**
     * Max sequence length for this model (prompt + completion).
     *
     * @return max seq len.
     */
    default int maxSeqLen() {
        return model().maxSeqLen();
    }
}
