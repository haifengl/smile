/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.asr.model.whisper;

import java.util.Arrays;
import java.util.Random;

/**
 * Picks the next token of a greedy decode from the logits, under the rules of the
 * generation config: tokens that are never produced, tokens that are not produced
 * first and, with timestamps, that timestamps come in pairs around a segment and
 * do not go back in time. The rules are those of OpenAI Whisper as
 * {@code transformers} applies them.
 *
 * @author Haifeng Li
 */
class WhisperSampler {
    private final WhisperGenerationConfig config;
    private final boolean timestamps;
    /** The first timestamp token, {@code <|0.00|>}. */
    private final int timestampBegin;

    WhisperSampler(WhisperGenerationConfig config, boolean timestamps) {
        this.config = config;
        this.timestamps = timestamps;
        this.timestampBegin = config.noTimestamps() + 1;
    }

    /**
     * Returns the next token.
     *
     * @param logits the scores of all tokens, which are overwritten.
     * @param generated the tokens generated so far, without the start tokens.
     * @param length the number of them.
     * @return the token with the largest score that the rules allow.
     */
    int next(float[] logits, int[] generated, int length) {
        return next(logits, generated, length, 0, null);
    }

    /**
     * Returns the next token, drawn at random if the temperature is positive.
     *
     * @param temperature divides the scores before they are turned into probabilities; 0 is greedy.
     * @param random the source of randomness, unused at temperature 0.
     */
    int next(float[] logits, int[] generated, int length, double temperature, Random random) {
        if (length == 0) {
            suppress(logits, config.beginSuppress());
        }
        suppress(logits, config.suppress());
        if (timestamps) {
            applyTimestampRules(logits, generated, length);
        }

        int best = 0;
        for (int i = 1; i < logits.length; i++) {
            if (logits[i] > logits[best]) best = i;
        }
        return temperature > 0 ? sample(logits, logits[best], temperature, random) : best;
    }

    private static int sample(float[] logits, float max, double temperature, Random random) {
        double[] cumulative = new double[logits.length];
        double sum = 0;
        for (int i = 0; i < logits.length; i++) {
            sum += Math.exp((logits[i] - max) / temperature);
            cumulative[i] = sum;
        }
        double at = random.nextDouble() * sum;
        int token = 0;
        while (cumulative[token] <= at) token++;
        return token;
    }

    private static void suppress(float[] logits, int[] ids) {
        for (int id : ids) {
            if (id < logits.length) logits[id] = Float.NEGATIVE_INFINITY;
        }
    }

    private void applyTimestampRules(float[] logits, int[] generated, int length) {
        // The start tokens say whether there are timestamps.
        logits[config.noTimestamps()] = Float.NEGATIVE_INFINITY;

        boolean last = length >= 1 && generated[length - 1] >= timestampBegin;
        boolean penultimate = length < 2 || generated[length - 2] >= timestampBegin;
        if (last) {
            if (penultimate) {
                // A pair is complete: text must follow.
                mask(logits, timestampBegin, logits.length);
            } else {
                // A segment has ended: its pair or the end of text must follow.
                mask(logits, 0, config.endOfText());
            }
        }

        for (int i = length - 1; i >= 0; i--) {
            if (generated[i] >= timestampBegin) {
                // The pair of an end timestamp may repeat it; a new end must be later than the start.
                int earliest = last && !penultimate ? generated[i] : generated[i] + 1;
                mask(logits, timestampBegin, earliest);
                break;
            }
        }

        if (length == 0) {
            mask(logits, 0, timestampBegin);
            mask(logits, timestampBegin + config.maxInitialTimestampIndex() + 1, logits.length);
        }

        // A timestamp is due if all of them together are likelier than any other token.
        double max = Double.NEGATIVE_INFINITY;
        for (int i = timestampBegin; i < logits.length; i++) {
            max = Math.max(max, logits[i]);
        }
        if (max == Double.NEGATIVE_INFINITY) return;
        double sum = 0;
        for (int i = timestampBegin; i < logits.length; i++) {
            sum += Math.exp(logits[i] - max);
        }
        float text = Float.NEGATIVE_INFINITY;
        for (int i = 0; i < timestampBegin; i++) {
            text = Math.max(text, logits[i]);
        }
        if (max + Math.log(sum) > text) {
            mask(logits, 0, timestampBegin);
        }
    }

    private static void mask(float[] logits, int from, int to) {
        if (from < to) {
            Arrays.fill(logits, from, Math.min(to, logits.length), Float.NEGATIVE_INFINITY);
        }
    }
}
