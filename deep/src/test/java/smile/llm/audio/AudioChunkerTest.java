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
package smile.llm.audio;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import smile.llm.audio.AudioChunker.Chunk;
import static org.junit.jupiter.api.Assertions.*;

public class AudioChunkerTest {
    private static float[] noise(int length) {
        float[] pcm = new float[length];
        for (int i = 0; i < length; i++) {
            pcm[i] = (float) Math.sin(i);
        }
        return pcm;
    }

    @Test
    public void testShortAudioIsOneChunk() {
        assertEquals(List.of(new Chunk(0, 48000)), AudioChunker.split(noise(48000), 48000, 16000));
        assertEquals(List.of(new Chunk(0, 1)), AudioChunker.split(noise(1), 48000, 16000));
    }

    @Test
    public void testCutsAtTheQuietestBlock() {
        float[] pcm = noise(100000);
        Arrays.fill(pcm, 40000, 41600, 0); // within the last 16000 samples of the first chunk
        Arrays.fill(pcm, 10000, 11600, 0); // too early to matter
        var chunks = AudioChunker.split(pcm, 48000, 16000);
        assertEquals(new Chunk(0, 40000), chunks.getFirst());
    }

    @Test
    public void testChunksCoverTheRecording() {
        float[] pcm = noise(500000);
        var chunks = AudioChunker.split(pcm, 48000, 16000);
        int offset = 0;
        for (Chunk chunk : chunks) {
            assertEquals(offset, chunk.offset());
            assertTrue(chunk.length() > 0 && chunk.length() <= 48000, chunk.toString());
            offset += chunk.length();
        }
        assertEquals(pcm.length, offset);
    }

    @Test
    public void testSearchShorterThanABlockCutsAtTheEnd() {
        assertEquals(new Chunk(0, 48000), AudioChunker.split(noise(50000), 48000, 100).getFirst());
        assertThrows(IllegalArgumentException.class, () -> AudioChunker.split(noise(10), 10, 10));
    }
}
