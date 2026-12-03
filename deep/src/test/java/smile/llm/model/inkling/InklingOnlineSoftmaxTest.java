/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.inkling;

import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The online-softmax recurrence of {@code InklingDraft.chunkedAttention} (running max {@code m}, normalizer {@code l} and
 * weighted sum {@code acc} per query, rescaled by {@code exp(m_old - m_new)} at every chunk) against the dense softmax
 * attention, on plain arrays (no GPU): the chunked form must give the same result whatever the chunk size.
 *
 * @author Haifeng Li
 */
public class InklingOnlineSoftmaxTest {
    private static double[] dense(double[] score, double[][] value) {
        double max = Double.NEGATIVE_INFINITY;
        for (double s : score) {
            max = Math.max(max, s);
        }
        double sum = 0;
        double[] out = new double[value[0].length];
        for (int i = 0; i < score.length; i++) {
            double p = Math.exp(score[i] - max);
            sum += p;
            for (int d = 0; d < out.length; d++) {
                out[d] += p * value[i][d];
            }
        }
        for (int d = 0; d < out.length; d++) {
            out[d] /= sum;
        }
        return out;
    }

    private static double[] chunked(double[] score, double[][] value, int chunk) {
        int dim = value[0].length;
        Double m = null;
        double l = 0;
        double[] acc = new double[dim];
        for (int off = 0; off < score.length; off += chunk) {
            int len = Math.min(chunk, score.length - off);
            double mc = Double.NEGATIVE_INFINITY;
            for (int i = 0; i < len; i++) {
                mc = Math.max(mc, score[off + i]);
            }
            double mNew = m == null ? mc : Math.max(m, mc);
            double lc = 0;
            double[] pv = new double[dim];
            for (int i = 0; i < len; i++) {
                double p = Math.exp(score[off + i] - mNew);
                lc += p;
                for (int d = 0; d < dim; d++) {
                    pv[d] += p * value[off + i][d];
                }
            }
            if (m == null) {
                l = lc;
                acc = pv;
            } else {
                double a = Math.exp(m - mNew);
                l = l * a + lc;
                for (int d = 0; d < dim; d++) {
                    acc[d] = acc[d] * a + pv[d];
                }
            }
            m = mNew;
        }
        for (int d = 0; d < dim; d++) {
            acc[d] /= l;
        }
        return acc;
    }

    @Test
    public void testGivenAnyChunkSizeThenOnlineSoftmaxEqualsDenseSoftmax() {
        Random random = new Random(3);
        int n = 5000, dim = 8;
        double[] score = new double[n];
        double[][] value = new double[n][dim];
        for (int i = 0; i < n; i++) {
            score[i] = random.nextGaussian() * 6 + (i == 4321 ? 40 : 0);            // a dominant key in a late chunk
            for (int d = 0; d < dim; d++) {
                value[i][d] = random.nextGaussian();
            }
        }
        double[] want = dense(score, value);
        for (int chunk : new int[]{1, 7, 64, 1024, 4999, 5000, 8192}) {
            assertArrayEquals(want, chunked(score, value, chunk), 1e-9, "chunk " + chunk);
        }
    }

    @Test
    public void testGivenLargeScoresThenNoOverflow() {
        double[] score = {1000, 1001, 999, 1002, 5, -3000};
        double[][] value = {{1}, {2}, {3}, {4}, {5}, {6}};
        assertArrayEquals(dense(score, value), chunked(score, value, 2), 1e-12);
    }
}
