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

/** Pillow's 8-bit separable bicubic resampler ({@code Image.resize(.., BICUBIC)}), in its fixed-point arithmetic. */
final class PilResample {
    private static final int PRECISION_BITS = 32 - 8 - 2;
    private static final double A = -0.5;

    private PilResample() {
    }

    private static double bicubic(double x) {
        if (x < 0) {
            x = -x;
        }
        if (x < 1.0) {
            return ((A + 2.0) * x - (A + 3.0)) * x * x + 1;
        }
        if (x < 2.0) {
            return (((x - 5) * x + 8) * x - 4) * A;
        }
        return 0.0;
    }

    /** Per output index: first input index and the fixed-point weights. */
    private record Coeffs(int[] start, int[][] weights) { }

    private static Coeffs coefficients(int inSize, int outSize) {
        double scale = (double) inSize / outSize;
        double filterScale = Math.max(scale, 1.0);
        double support = 2.0 * filterScale;
        int[] start = new int[outSize];
        int[][] weights = new int[outSize][];
        for (int xx = 0; xx < outSize; xx++) {
            double center = (xx + 0.5) * scale;
            int xmin = (int) (center - support + 0.5);
            if (xmin < 0) {
                xmin = 0;
            }
            int xmax = (int) (center + support + 0.5);
            if (xmax > inSize) {
                xmax = inSize;
            }
            xmax -= xmin;
            double[] k = new double[xmax];
            double ww = 0;
            for (int x = 0; x < xmax; x++) {
                double w = bicubic((x + xmin - center + 0.5) / filterScale);
                k[x] = w;
                ww += w;
            }
            int[] fixed = new int[xmax];
            for (int x = 0; x < xmax; x++) {
                double w = ww == 0 ? k[x] : k[x] / ww;
                fixed[x] = (int) (w < 0 ? -0.5 + w * (1 << PRECISION_BITS) : 0.5 + w * (1 << PRECISION_BITS));
            }
            start[xx] = xmin;
            weights[xx] = fixed;
        }
        return new Coeffs(start, weights);
    }

    private static byte clip(int v) {
        int r = v >> PRECISION_BITS;
        return (byte) (r < 0 ? 0 : Math.min(r, 255));
    }

    /** Resizes interleaved RGB bytes: the horizontal pass first, then the vertical one, each skipped when the size is unchanged. */
    static byte[] bicubic(byte[] src, int w, int h, int ow, int oh) {
        byte[] cur = src;
        int curW = w;
        if (ow != w) {
            Coeffs c = coefficients(w, ow);
            byte[] out = new byte[ow * h * 3];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < ow; x++) {
                    int[] k = c.weights()[x];
                    int s = c.start()[x];
                    for (int ch = 0; ch < 3; ch++) {
                        int acc = 1 << (PRECISION_BITS - 1);
                        for (int i = 0; i < k.length; i++) {
                            acc += (cur[(y * curW + s + i) * 3 + ch] & 255) * k[i];
                        }
                        out[(y * ow + x) * 3 + ch] = clip(acc);
                    }
                }
            }
            cur = out;
            curW = ow;
        }
        if (oh != h) {
            Coeffs c = coefficients(h, oh);
            byte[] out = new byte[curW * oh * 3];
            for (int y = 0; y < oh; y++) {
                int[] k = c.weights()[y];
                int s = c.start()[y];
                for (int x = 0; x < curW; x++) {
                    for (int ch = 0; ch < 3; ch++) {
                        int acc = 1 << (PRECISION_BITS - 1);
                        for (int i = 0; i < k.length; i++) {
                            acc += (cur[((s + i) * curW + x) * 3 + ch] & 255) * k[i];
                        }
                        out[(y * curW + x) * 3 + ch] = clip(acc);
                    }
                }
            }
            cur = out;
        }
        return cur;
    }
}
