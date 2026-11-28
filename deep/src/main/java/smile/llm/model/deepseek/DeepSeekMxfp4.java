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

import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;

/**
 * Converts the checkpoint's MXFP4 routed-expert weights (E2M1, one power-of-two E8M0 scale per 32 inputs) to the
 * NVFP4 layout of the Marlin MoE kernel (E2M1, one E4M3 scale per 16 inputs, plus a float global scale: the weight is
 * {@code fp4 * scale / global}). The nibble order is the same, so the packed bytes are reused as they are.
 *
 * <p>An E8M0 scale {@code 2^k} becomes the E4M3 scale {@code 2^(k+shift)} with global scale {@code 2^shift}
 * (32 by default). Only normal E4M3 numbers are produced, which hold 15 consecutive powers of two ({@code 2^-6} to
 * {@code 2^8}), so the conversion is lossless whenever the exponents of one weight matrix span at most 15 values.
 * The shift is chosen per expert and matrix by {@link #shiftFor}: the layer's preferred shift when it fits (so every
 * matrix that converted before still converts bit for bit), otherwise the smallest shift that makes the smallest
 * scale a normal number. The routed experts of the backbone use {@code -9..-1} in the layers checked so far; the
 * DSpark stages go lower, and the 1017 checkpoint's reach {@code -16..0} over a stage but at most 14 values within
 * any one matrix. {@link #toNvfp4} throws when a matrix does not fit.
 *
 * @author Haifeng Li
 */
final class DeepSeekMxfp4 {
    /** The global scale paired with the converted scales. */
    static final float GLOBAL = 32f;
    private static final int SHIFT = 5;

    private DeepSeekMxfp4() {
    }

    /**
     * Converts E8M0 scales {@code [N, K/32]} to E4M3 scales {@code [N, K/16]}.
     *
     * @param e8m0 the checkpoint's scales (uint8 or float8_e8m0 viewed as bytes).
     * @return float8_e4m3fn scales, each input scale repeated for its two 16-wide groups.
     */
    static Tensor toNvfp4(Tensor e8m0) {
        return toNvfp4(e8m0, SHIFT);
    }

    /** The global scale paired with scales converted with {@code shift}: {@code 2^shift}. */
    static float global(int shift) {
        return (float) Math.scalb(1.0, shift);
    }

    /** The smallest exponent of a normal E4M3 power of two (field 1). */
    private static final int MIN_NORMAL = -6;
    /** The largest exponent of an E4M3 power of two (field 15, mantissa 0). */
    private static final int MAX_EXPONENT = 8;

    /**
     * Returns the smallest and the largest E8M0 exponent of the scales.
     *
     * @param e8m0 the checkpoint's scales (uint8 or float8_e8m0 viewed as bytes).
     * @return {@code {min, max}} of {@code k}, where each scale is {@code 2^k}.
     */
    static long[] exponentRange(Tensor e8m0) {
        Tensor b = e8m0.dtype() == ScalarType.UInt8 ? e8m0 : Aten.one("aten::view.dtype", e8m0, ScalarType.UInt8);
        Tensor k = Aten.one("aten::sub.Scalar", b.to(ScalarType.Int32), 127);
        return new long[]{Aten.one("aten::min", k).longValue(), Aten.one("aten::max", k).longValue()};
    }

    /**
     * Chooses the shift for a weight matrix whose scales have exponents {@code min..max}: {@code preferred} if every
     * scale stays a normal E4M3 number, otherwise the smallest shift that makes {@code min} one.
     *
     * @param min       the smallest E8M0 exponent of the matrix (of {@code w1} and {@code w3} together for the gate-up
     *                  projection, which shares one global scale).
     * @param max       the largest exponent.
     * @param preferred the shift to keep when it fits.
     * @return the shift, to pass to {@link #toNvfp4(Tensor, int)} and {@link #global(int)}.
     * @throws IllegalArgumentException if the exponents span more powers of two than normal E4M3 holds.
     */
    static int shiftFor(long min, long max, int preferred) {
        if (min + preferred >= MIN_NORMAL && max + preferred <= MAX_EXPONENT) {
            return preferred;
        }
        long shift = MIN_NORMAL - min;
        if (max + shift > MAX_EXPONENT) {
            throw new IllegalArgumentException("E8M0 exponents " + min + ".." + max + " span " + (max - min + 1)
                    + " powers of two; normal E4M3 holds " + (MAX_EXPONENT - MIN_NORMAL + 1));
        }
        return (int) shift;
    }

    /**
     * {@link #toNvfp4(Tensor)} with a larger shift for layers whose E8M0 exponents reach below the range the default
     * shift covers (the DSpark stages use {@code -12..-3}; shift 6 maps them into E4M3's normal range).
     */
    static Tensor toNvfp4(Tensor e8m0, int shift) {
        Tensor b = e8m0.dtype() == ScalarType.UInt8 ? e8m0 : Aten.one("aten::view.dtype", e8m0, ScalarType.UInt8);
        Tensor k = Aten.one("aten::sub.Scalar", b.to(ScalarType.Int32), 127);
        long min = Aten.one("aten::min", k).longValue();
        long max = Aten.one("aten::max", k).longValue();
        // E4M3 power of two 2^j has exponent field j + 7 (normal numbers, j >= -6). Subnormals (mantissa bit 2^(j+9),
        // j >= -9) are not produced: the field encoding below cannot express them.
        if (min + shift < MIN_NORMAL || max + shift > MAX_EXPONENT) {
            throw new IllegalArgumentException("E8M0 exponents " + min + ".." + max + " do not fit E4M3 with global scale " + global(shift));
        }
        Tensor field = Aten.one("aten::bitwise_left_shift.Tensor_Scalar",
                Aten.one("aten::add.Scalar", k, 7 + shift), 3);
        Tensor bytes = Aten.one("aten::repeat_interleave.self_int", field.to(ScalarType.UInt8), 2L, 1L);
        return Aten.one("aten::view.dtype", bytes, ScalarType.Float8e4m3fn);
    }
}
