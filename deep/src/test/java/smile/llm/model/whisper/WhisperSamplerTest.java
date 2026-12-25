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
package smile.llm.model.whisper;

import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class WhisperSamplerTest {
    private static final int EOT = 3, NO_TIMESTAMPS = 8, T0 = 9, VOCAB = 20;
    private static final WhisperGenerationConfig CONFIG = new WhisperGenerationConfig(Map.of("en", 4), 5, EOT,
            6, 7, NO_TIMESTAMPS, new int[] {2}, new int[] {0}, 2, 16);

    /** All tokens score 0 except the given ones, as {@code token, score} pairs. */
    private static float[] logits(float... pairs) {
        float[] logits = new float[VOCAB];
        for (int i = 0; i < pairs.length; i += 2) {
            logits[(int) pairs[i]] = pairs[i + 1];
        }
        return logits;
    }

    private static int next(boolean timestamps, float[] logits, int... generated) {
        return new WhisperSampler(CONFIG, timestamps).next(logits, generated, generated.length);
    }

    private static boolean allowed(float[] logits, int token) {
        return logits[token] != Float.NEGATIVE_INFINITY;
    }

    @Test
    public void testSuppressedTokensAreNeverProduced() {
        assertEquals(1, next(false, logits(0, 9, 2, 8, 1, 7)));       // 0 not first, 2 never
        assertEquals(0, next(false, logits(0, 9, 2, 8, 1, 7), 1));    // 0 later
    }

    @Test
    public void testSamplingKeepsTheRules() {
        var sampler = new WhisperSampler(CONFIG, false);
        var random = new java.util.Random(1);
        java.util.Set<Integer> tokens = new java.util.HashSet<>();
        for (int i = 0; i < 200; i++) {
            tokens.add(sampler.next(logits(1, 1, 2, 9), new int[0], 0, 1.0, random));
        }
        assertTrue(tokens.size() > 1, tokens.toString());
        assertFalse(tokens.contains(0) || tokens.contains(2), tokens.toString()); // suppressed
        assertEquals(1, sampler.next(logits(1, 100), new int[0], 0, 0.2, random));
    }

    @Test
    public void testRepetitiveText() {
        assertFalse(WhisperModel.isRepetitive(""));
        assertFalse(WhisperModel.isRepetitive("When you call someone far away, you are using a satellite."));
        assertTrue(WhisperModel.isRepetitive("\u6c34\u306e\u4e2d\u306b\u3042\u308b".repeat(20)));
        assertEquals(48, WhisperModel.tokenLimit(16000));
        assertEquals(512, WhisperModel.tokenLimit(30 * 16000));
    }

    @Test
    public void testWithoutTimestampsNoTimestampRuleApplies() {
        assertEquals(T0 + 7, next(false, logits(T0 + 7, 5), 1, T0));
    }

    @Test
    public void testFirstTokenIsAnEarlyTimestamp() {
        float[] logits = logits(1, 9, T0 + 7, 8, T0 + 2, 1);
        assertEquals(T0 + 2, next(true, logits));                     // at most 2 steps in
        assertFalse(allowed(logits, 1));
        assertFalse(allowed(logits, NO_TIMESTAMPS));
    }

    @Test
    public void testTextFollowsAPairOfTimestamps() {
        float[] logits = logits(T0 + 5, 9, 1, 1);
        assertEquals(1, next(true, logits, T0, 1, T0 + 4, T0 + 4));
        assertFalse(allowed(logits, T0 + 5));
    }

    @Test
    public void testASingleTimestampIsPairedOrEndsTheText() {
        float[] logits = logits(1, 9, T0 + 4, 2);
        assertEquals(T0 + 4, next(true, logits, T0, 1, T0 + 4));      // the pair repeats it
        assertFalse(allowed(logits, 1));
        assertFalse(allowed(logits, T0 + 3));
        assertEquals(EOT, next(true, logits(EOT, 9), T0, 1, T0 + 4));
    }

    @Test
    public void testANewEndTimestampIsLaterThanTheStart() {
        float[] logits = logits(T0 + 4, 9, T0 + 5, 2, 1, 1);
        next(true, logits, T0 + 4, T0 + 4, 1);
        assertFalse(allowed(logits, T0 + 4));
        assertTrue(allowed(logits, T0 + 5));
    }

    @Test
    public void testTimestampsWinTogetherOverText() {
        // 11 timestamps of score 1 are likelier together than one token of score 2, though none is alone.
        float[] pairs = new float[2 * 12];
        for (int i = 0; i < 11; i++) {
            pairs[2 * i] = T0 + i;
            pairs[2 * i + 1] = 1;
        }
        pairs[22] = 1;
        pairs[23] = 2;
        assertEquals(T0 + 1, next(true, logits(pairs), T0, 1));

        float[] clear = logits(1, 20);
        assertEquals(1, next(true, clear, T0, 1));
        assertTrue(Arrays.stream(new int[] {T0 + 1, T0 + 10}).allMatch(t -> allowed(clear, t)));
    }
}
