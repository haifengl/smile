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

import smile.llm.ChatOptions;
import smile.llm.GenerationListener;
import smile.llm.Message;

/**
 * One generation job submitted to {@link InferenceEngine}.
 *
 * @param promptTokens           token ids (required unless {@code dialog} is set).
 * @param dialog                 optional chat turns; encoded by the engine when
 *                               {@code promptTokens} is {@code null}.
 * @param multimodal             optional preprocessed media (images/video); when
 *                               set, {@code promptTokens} should match {@code multimodal.inputIds()}.
 * @param maxGenLen              max new tokens.
 * @param temperature            sampling temperature.
 * @param topp                   nucleus top-p.
 * @param logprobs               whether to return log-probabilities.
 * @param seed                   RNG seed; {@code 0} = non-deterministic.
 * @param listener               optional per-request listener.
 * @param chatOptions            optional tool-calling options.
 * @param speculative            when {@code true}, use native MTP draft/verify if available.
 * @param numSpeculativeTokens   draft depth; {@code <= 0} uses the model default.
 * @param minp                   min-p threshold; {@code 0} is off.
 *
 * @author Haifeng Li
 */
public record GenerationRequest(
        int[] promptTokens,
        Message[] dialog,
        MultimodalPrompt multimodal,
        int maxGenLen,
        double temperature,
        double topp,
        boolean logprobs,
        long seed,
        GenerationListener listener,
        ChatOptions chatOptions,
        boolean speculative,
        int numSpeculativeTokens,
        double minp) {

    /**
     * This request with a min-p threshold: tokens less likely than {@code value} times the most likely one are not
     * sampled.
     *
     * @param value the threshold in {@code [0, 1]}; {@code 0} is off.
     * @return the new request.
     */
    public GenerationRequest withMinP(double value) {
        if (!(value >= 0 && value <= 1)) {
            throw new IllegalArgumentException("min_p must be in [0, 1]: " + value);
        }
        return new GenerationRequest(promptTokens, dialog, multimodal, maxGenLen, temperature, topp, logprobs, seed,
                listener, chatOptions, speculative, numSpeculativeTokens, value);
    }

    /**
     * Builds a request from already-tokenized prompt ids.
     *
     * @param promptTokens prompt token ids.
     * @param maxGenLen    maximum generated tokens.
     * @param temperature  sampling temperature.
     * @param topp         nucleus sampling threshold.
     * @param logprobs     whether to return log probabilities.
     * @param seed         RNG seed.
     * @param listener     optional generation listener, or {@code null}.
     * @return new generation request.
     */
    public static GenerationRequest ofTokens(int[] promptTokens, int maxGenLen,
                                             double temperature, double topp,
                                             boolean logprobs, long seed,
                                             GenerationListener listener) {
        return ofTokens(promptTokens, maxGenLen, temperature, topp, logprobs, seed, listener, null);
    }

    /**
     * Builds a request from already-tokenized prompt ids with chat options.
     *
     * @param promptTokens prompt token ids.
     * @param maxGenLen    maximum generated tokens.
     * @param temperature  sampling temperature.
     * @param topp         nucleus sampling threshold.
     * @param logprobs     whether to return log probabilities.
     * @param seed         RNG seed.
     * @param listener     optional generation listener, or {@code null}.
     * @param chatOptions  optional chat options, or {@code null}.
     * @return new generation request.
     */
    public static GenerationRequest ofTokens(int[] promptTokens, int maxGenLen,
                                             double temperature, double topp,
                                             boolean logprobs, long seed,
                                             GenerationListener listener,
                                             ChatOptions chatOptions) {
        return ofTokens(promptTokens, maxGenLen, temperature, topp, logprobs, seed,
                listener, chatOptions, false, 0);
    }

    /**
     * Builds a request from already-tokenized prompt ids with speculation flags.
     *
     * @param promptTokens          prompt token ids.
     * @param maxGenLen             maximum generated tokens.
     * @param temperature           sampling temperature.
     * @param topp                  nucleus sampling threshold.
     * @param logprobs              whether to return log probabilities.
     * @param seed                  RNG seed.
     * @param listener              optional generation listener, or {@code null}.
     * @param chatOptions           optional chat options, or {@code null}.
     * @param speculative           whether speculative decoding is requested.
     * @param numSpeculativeTokens  draft tokens when speculative.
     * @return new generation request.
     */
    public static GenerationRequest ofTokens(int[] promptTokens, int maxGenLen,
                                             double temperature, double topp,
                                             boolean logprobs, long seed,
                                             GenerationListener listener,
                                             ChatOptions chatOptions,
                                             boolean speculative,
                                             int numSpeculativeTokens) {
        if (promptTokens == null) {
            throw new IllegalArgumentException("promptTokens must not be null");
        }
        return new GenerationRequest(promptTokens, null, null, maxGenLen, temperature, topp,
                logprobs, seed, listener, chatOptions, speculative, numSpeculativeTokens, 0);
    }

    /**
     * Builds a multimodal request (vision embeds spliced during prefill).
     *
     * @param multimodal  processed multimodal inputs.
     * @param maxGenLen   maximum generated tokens.
     * @param temperature sampling temperature.
     * @param topp        nucleus sampling threshold.
     * @param logprobs    whether to return log probabilities.
     * @param seed        RNG seed.
     * @param listener    optional generation listener, or {@code null}.
     * @return new generation request.
     */
    public static GenerationRequest ofMultimodal(MultimodalPrompt multimodal,
                                                 int maxGenLen, double temperature, double topp,
                                                 boolean logprobs, long seed,
                                                 GenerationListener listener) {
        return ofMultimodal(multimodal, maxGenLen, temperature, topp, logprobs, seed, listener, null);
    }

    /**
     * Builds a multimodal request with chat options.
     *
     * @param multimodal  processed multimodal inputs.
     * @param maxGenLen   maximum generated tokens.
     * @param temperature sampling temperature.
     * @param topp        nucleus sampling threshold.
     * @param logprobs    whether to return log probabilities.
     * @param seed        RNG seed.
     * @param listener    optional generation listener, or {@code null}.
     * @param chatOptions optional chat options, or {@code null}.
     * @return new generation request.
     */
    public static GenerationRequest ofMultimodal(MultimodalPrompt multimodal,
                                                 int maxGenLen, double temperature, double topp,
                                                 boolean logprobs, long seed,
                                                 GenerationListener listener,
                                                 ChatOptions chatOptions) {
        return ofMultimodal(multimodal, maxGenLen, temperature, topp, logprobs, seed,
                listener, chatOptions, false, 0);
    }

    /**
     * Builds a multimodal request with speculation flags.
     *
     * @param multimodal            processed multimodal inputs.
     * @param maxGenLen             maximum generated tokens.
     * @param temperature           sampling temperature.
     * @param topp                  nucleus sampling threshold.
     * @param logprobs              whether to return log probabilities.
     * @param seed                  RNG seed.
     * @param listener              optional generation listener, or {@code null}.
     * @param chatOptions           optional chat options, or {@code null}.
     * @param speculative           whether speculative decoding is requested.
     * @param numSpeculativeTokens  draft tokens when speculative.
     * @return new generation request.
     */
    public static GenerationRequest ofMultimodal(MultimodalPrompt multimodal,
                                                 int maxGenLen, double temperature, double topp,
                                                 boolean logprobs, long seed,
                                                 GenerationListener listener,
                                                 ChatOptions chatOptions,
                                                 boolean speculative,
                                                 int numSpeculativeTokens) {
        if (multimodal == null) {
            throw new IllegalArgumentException("multimodal must not be null");
        }
        return new GenerationRequest(multimodal.inputIds(), null, multimodal, maxGenLen,
                temperature, topp, logprobs, seed, listener, chatOptions,
                speculative, numSpeculativeTokens, 0);
    }

    /**
     * Builds a request from a chat dialog (encoded at execution time).
     *
     * @param dialog      chat messages.
     * @param maxGenLen   maximum generated tokens.
     * @param temperature sampling temperature.
     * @param topp        nucleus sampling threshold.
     * @param logprobs    whether to return log probabilities.
     * @param seed        RNG seed.
     * @param listener    optional generation listener, or {@code null}.
     * @return new generation request.
     */
    public static GenerationRequest ofDialog(Message[] dialog, int maxGenLen,
                                             double temperature, double topp,
                                             boolean logprobs, long seed,
                                             GenerationListener listener) {
        return ofDialog(dialog, null, maxGenLen, temperature, topp, logprobs, seed, listener);
    }

    /**
     * Builds a request from a chat dialog with chat options.
     *
     * @param dialog      chat messages.
     * @param chatOptions chat options, or {@code null}.
     * @param maxGenLen   maximum generated tokens.
     * @param temperature sampling temperature.
     * @param topp        nucleus sampling threshold.
     * @param logprobs    whether to return log probabilities.
     * @param seed        RNG seed.
     * @param listener    optional generation listener, or {@code null}.
     * @return new generation request.
     */
    public static GenerationRequest ofDialog(Message[] dialog, ChatOptions chatOptions,
                                             int maxGenLen, double temperature, double topp,
                                             boolean logprobs, long seed,
                                             GenerationListener listener) {
        return ofDialog(dialog, chatOptions, maxGenLen, temperature, topp, logprobs, seed,
                listener, false, 0);
    }

    /**
     * Builds a request from a chat dialog with speculation flags.
     *
     * @param dialog                chat messages.
     * @param chatOptions           chat options, or {@code null}.
     * @param maxGenLen             maximum generated tokens.
     * @param temperature           sampling temperature.
     * @param topp                  nucleus sampling threshold.
     * @param logprobs              whether to return log probabilities.
     * @param seed                  RNG seed.
     * @param listener              optional generation listener, or {@code null}.
     * @param speculative           whether speculative decoding is requested.
     * @param numSpeculativeTokens  draft tokens when speculative.
     * @return new generation request.
     */
    public static GenerationRequest ofDialog(Message[] dialog, ChatOptions chatOptions,
                                             int maxGenLen, double temperature, double topp,
                                             boolean logprobs, long seed,
                                             GenerationListener listener,
                                             boolean speculative,
                                             int numSpeculativeTokens) {
        if (dialog == null) {
            throw new IllegalArgumentException("dialog must not be null");
        }
        return new GenerationRequest(null, dialog, null, maxGenLen, temperature, topp,
                logprobs, seed, listener, chatOptions, speculative, numSpeculativeTokens, 0);
    }

    /**
     * Returns whether vision prefill is required.
     *
     * @return {@code true} when vision prefill is required.
     */
    public boolean hasMultimodal() {
        return multimodal != null && multimodal.hasVision();
    }
}
