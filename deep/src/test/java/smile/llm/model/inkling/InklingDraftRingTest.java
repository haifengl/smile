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
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.torch.Aten;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The ring layout of the draft's sliding layers against the plain one-row-per-position layout, on a model of the cache that
 * keeps a value per position (no GPU): the same sequence of absorbs (long prefill chunks and short accepted blocks), block
 * writes, window reads, snapshots and restores must read the same values from both.
 *
 * @author Haifeng Li
 */
public class InklingDraftRingTest {
    private static final int WINDOW = 1024, BLOCK = 8;
    private static final int RING = DraftRing.rows(WINDOW, BLOCK);

    /** One sliding layer's cache: a value per position, or a ring of slots. */
    private static final class Cache {
        final long[] rows;                 // position -> value (plain) or slot -> value (ring)
        final boolean ring;

        Cache(int capacity, boolean ring) {
            this.ring = ring;
            this.rows = new long[ring ? RING : capacity];
            java.util.Arrays.fill(rows, -1);
        }

        void write(int pos, long value) {
            rows[ring ? pos % RING : pos] = value;
        }

        long read(int pos) {
            return rows[ring ? pos % RING : pos];
        }

        /** What the model does for an absorb of {@code n} rows at {@code start}: a ring skips the rows it cannot keep. */
        void absorb(int start, int n) {
            int from = ring ? DraftRing.skip(n, RING) : 0;
            for (int i = from; i < n; i++) {
                write(start + from + (i - from), 1_000_000L + start + i);
            }
        }

        void block(int anchor) {
            for (int i = 0; i < BLOCK; i++) {
                write(anchor + i, -1_000_000L - (anchor + i));
            }
        }
    }

    /** The keys the draft attention reads for a block at {@code anchor}: positions {@code [end - window - block, end)}. */
    private static long[] window(Cache c, int anchor) {
        int end = anchor + BLOCK;
        int s0 = Math.max(0, end - WINDOW - BLOCK);
        long[] out = new long[end - s0];
        for (int i = 0; i < out.length; i++) {
            out[i] = c.read(s0 + i);
        }
        return out;
    }

    @Test
    public void testSlotsAreModuloAndDistinct() {
        assertArrayEquals(new long[]{1038, 1039, 0, 1, 2}, DraftRing.slots(1038, 5, RING));
        assertEquals(1040, RING);
        assertEquals(0, DraftRing.skip(100, RING));
        assertEquals(0, DraftRing.skip(RING, RING));
        assertEquals(4096 - RING, DraftRing.skip(4096, RING));
        long[] all = DraftRing.slots(12345, RING, RING);
        assertEquals(RING, java.util.Arrays.stream(all).distinct().count(), "a full ring is a permutation of the slots");
        assertThrows(IllegalArgumentException.class, () -> DraftRing.slots(0, RING + 1, RING));
    }

    @Test
    public void testGivenPrefillAndAcceptedBlocksThenRingReadsWhatThePlainCacheReads() {
        int capacity = 40000;
        Cache plain = new Cache(capacity, false), ring = new Cache(capacity, true);
        Random random = new Random(42);
        int pos = 0;
        int[] chunks = {4096, 4096, 3000, 1, 17, 4096, 1039, 1040, 1041};      // around the ring size too
        for (int n : chunks) {
            plain.absorb(pos, n);
            ring.absorb(pos, n);
            pos += n;
            plain.block(pos);                      // the draft writes its block rows before it attends, as the model does
            ring.block(pos);
            assertArrayEquals(window(plain, pos), window(ring, pos), "after absorbing up to " + pos);
        }
        for (int round = 0; round < 3000; round++) {
            plain.block(pos);
            ring.block(pos);
            assertArrayEquals(window(plain, pos), window(ring, pos), "block at " + pos);
            int kept = 1 + random.nextInt(BLOCK);
            plain.absorb(pos, kept);
            ring.absorb(pos, kept);
            pos += kept;
        }
        assertTrue(pos > 8000, "the ring wrapped many times");
    }

    @Test
    public void testGivenSnapshotThenRestoredRingReadsTheSame() {
        int capacity = 40000;
        for (int length : new int[]{300, 1039, 1040, 1041, 2048, 5000, 32768}) {
            Cache plain = new Cache(capacity, false), ring = new Cache(capacity, true);
            int pos = 0;
            while (pos < length) {
                int n = Math.min(4096, length - pos);
                plain.absorb(pos, n);
                ring.absorb(pos, n);
                pos += n;
            }
            plain.block(length);                                      // rows past the context, as a draft round leaves them
            ring.block(length);
            // snapshot: the last min(length, ring) positions, read out of the ring by position
            int n = Math.min(length, RING);
            long[] saved = new long[n];
            for (int i = 0; i < n; i++) {
                saved[i] = ring.read(length - n + i);
            }
            // restore into a fresh ring, as a request that hits the prefix cache does
            Cache restored = new Cache(capacity, true);
            for (int i = 0; i < n; i++) {
                restored.write(length - n + i, saved[i]);
            }
            Random random = new Random(length);
            int at = length;
            for (int round = 0; round < 400; round++) {
                plain.block(at);
                restored.block(at);
                assertArrayEquals(window(plain, at), window(restored, at), "after restoring " + length + ", block at " + at);
                int kept = 1 + random.nextInt(BLOCK);
                plain.absorb(at, kept);
                restored.absorb(at, kept);
                at += kept;
            }
        }
    }

    @Test
    @Tag("integration")
    public void testGivenRingStateThenSlidingLayersHaveAFixedSizeAndOnlyGlobalOnesGrow() {
        boolean torch;
        try {
            torch = Aten.isAvailable();
        } catch (Throwable t) {
            torch = false;
        }
        Assumptions.assumeTrue(torch, "libsmile_torch unavailable");
        // layers 0, 1, 3, 4 sliding with a window of 16, layer 2 global; 2 KV heads of 8
        InklingDraft.Config cfg = new InklingDraft.Config(32, 5, 4, 2, 8, 64, 1e-6, 10000.0,
                new int[]{0, 1, 3, 4}, 16, 8, 4, new int[]{1, 2});
        int ring = cfg.ringRows();
        assertEquals(32, ring, "window 16 + block 8 + 8");
        try (InklingDraft.State plain = new InklingDraft.State(cfg, 100, Device.CPU(), false);
             InklingDraft.State ringed = new InklingDraft.State(cfg, 100, Device.CPU(), true)) {
            for (int layer = 0; layer < 5; layer++) {
                assertArrayEquals(new long[]{2, 100, 8}, plain.k[layer].shape());
                assertArrayEquals(new long[]{2, cfg.isLocal(layer) ? ring : 100, 8}, ringed.k[layer].shape(), "layer " + layer);
                assertArrayEquals(ringed.k[layer].shape(), ringed.v[layer].shape());
                assertEquals(cfg.isLocal(layer), ringed.ringLayer[layer]);
                assertFalse(plain.ringLayer[layer]);
            }
            ringed.grow(300);
            assertEquals(300, ringed.capacity);
            for (int layer = 0; layer < 5; layer++) {
                assertArrayEquals(new long[]{2, cfg.isLocal(layer) ? ring : 300, 8}, ringed.k[layer].shape(), "after growing, layer " + layer);
            }
        }
    }

    @Test
    public void testGivenRingThenSlotsHoldNoMoreThanTheFixedSize() {
        // the memory argument: four sliding layers of a fixed 1040 slots instead of one row per position
        int perRow = 2 * 8 * 128 * 2;                                   // K and V, 8 heads of 128, bf16
        long plainBytes = 5L * 262144 * perRow;
        long ringBytes = 4L * RING * perRow + 1L * 262144 * perRow;      // 4 sliding layers + 1 global
        assertEquals(20 * 1024, perRow * 5, "20 KiB per token with five full layers");
        assertTrue(ringBytes * 4 < plainBytes * 1.1, "about a fifth of the bytes at 262k tokens");
    }
}
