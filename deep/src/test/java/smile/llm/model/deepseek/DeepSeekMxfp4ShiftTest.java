/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.deepseek;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shift selection for the MXFP4 to NVFP4 scale conversion (pure arithmetic: no CUDA, no checkpoint).
 *
 * @author Haifeng Li
 */
public class DeepSeekMxfp4ShiftTest {
    /** Every scale 2^(k+shift) must be a normal E4M3 number: -6 <= k + shift <= 8. */
    private static void assertNormal(long min, long max, int shift) {
        assertTrue(min + shift >= -6, "min " + min + " shift " + shift);
        assertTrue(max + shift <= 8, "max " + max + " shift " + shift);
    }

    @Test
    public void testGivenRangeThatFitsThenPreferredShiftIsKept() {
        // the backbone (-9..-1) and the older DSpark stages (-12..-3) converted with 5 and 6 before: unchanged
        assertEquals(5, DeepSeekMxfp4.shiftFor(-9, -1, 5));
        assertEquals(6, DeepSeekMxfp4.shiftFor(-12, -3, 6));
        assertEquals(5, DeepSeekMxfp4.shiftFor(-11, 3, 5));
    }

    @Test
    public void testGivenExponentsBelowPreferredShiftThenShiftIsRaised() {
        // the failing matrix of DeepSeek-V4.1-Flash-1017 (mtp.*): -15..-3 with the preferred shift 6
        int shift = DeepSeekMxfp4.shiftFor(-15, -3, 6);
        assertEquals(9, shift);
        assertNormal(-15, -3, shift);
        assertEquals(512.0f, DeepSeekMxfp4.global(shift));
        // the widest matrices of the checkpoint: 14 powers of two each. (A whole stage, e.g. -15..0 of mtp.2, is wider
        // than normal E4M3 holds, which is why the shift is chosen per expert and matrix.)
        for (long[] r : new long[][]{{-16, -3}, {-15, -2}}) {
            int s = DeepSeekMxfp4.shiftFor(r[0], r[1], 6);
            assertNormal(r[0], r[1], s);
        }
    }

    @Test
    public void testGivenExponentsAboveRangeThenShiftIsLowered() {
        int shift = DeepSeekMxfp4.shiftFor(-2, 12, 5);
        assertEquals(-4, shift);
        assertNormal(-2, 12, shift);
        assertEquals(1.0f / 16, DeepSeekMxfp4.global(-4));
    }

    @Test
    public void testGivenFifteenPowersOfTwoThenFitsAndSixteenThrows() {
        int shift = DeepSeekMxfp4.shiftFor(-20, -6, 5);   // 15 values: exactly the normal E4M3 range
        assertNormal(-20, -6, shift);
        assertThrows(IllegalArgumentException.class, () -> DeepSeekMxfp4.shiftFor(-20, -5, 5));
        assertThrows(IllegalArgumentException.class, () -> DeepSeekMxfp4.shiftFor(-15, 0, 6));   // a whole mtp.2 stage
    }
}
