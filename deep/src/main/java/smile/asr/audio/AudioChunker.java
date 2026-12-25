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
package smile.asr.audio;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts a long recording into chunks that a model can take, at quiet points so
 * that words are not cut apart. It finds the points as vLLM does: the quietest
 * of the short blocks near the end of each chunk.
 *
 * @author Haifeng Li
 */
public final class AudioChunker {
    /** The length of the blocks whose energy is compared, 100 ms at 16 kHz. */
    private static final int BLOCK = 1600;

    private AudioChunker() { }

    /**
     * A part of a recording.
     *
     * @param offset the first sample.
     * @param length the number of samples.
     */
    public record Chunk(int offset, int length) { }

    /**
     * Splits a recording. The chunks follow each other without gap or overlap.
     *
     * @param pcm the samples.
     * @param maxLength the largest number of samples of a chunk.
     * @param search how many samples before the largest length may be searched for a quiet point.
     * @return the chunks, at least one.
     */
    public static List<Chunk> split(float[] pcm, int maxLength, int search) {
        if (maxLength <= 0 || search <= 0 || search >= maxLength) {
            throw new IllegalArgumentException("Invalid chunk length " + maxLength + " or search " + search);
        }
        List<Chunk> chunks = new ArrayList<>();
        int offset = 0;
        while (pcm.length - offset > maxLength) {
            int end = offset + maxLength;
            int cut = quietest(pcm, end - search, end);
            chunks.add(new Chunk(offset, cut - offset));
            offset = cut;
        }
        chunks.add(new Chunk(offset, pcm.length - offset));
        return chunks;
    }

    /** Returns the start of the block with the least energy in [from, to), or {@code to} if none fits. */
    private static int quietest(float[] pcm, int from, int to) {
        int best = to;
        double least = Double.POSITIVE_INFINITY;
        for (int i = from; i + BLOCK <= to; i += BLOCK) {
            double energy = 0;
            for (int j = i; j < i + BLOCK; j++) {
                energy += (double) pcm[j] * pcm[j];
            }
            if (energy < least) {
                least = energy;
                best = i;
            }
        }
        return best;
    }
}
