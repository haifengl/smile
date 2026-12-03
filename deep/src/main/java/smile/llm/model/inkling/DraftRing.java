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
package smile.llm.model.inkling;

/**
 * Slot arithmetic of the draft's ring-buffered sliding layers. A sliding draft layer reads only the last
 * {@code window + block} positions before the end of a block, so its cache can be a ring of
 * {@code window + block + 8} slots (the rows a snapshot keeps) instead of one row per position: position {@code p} lives in
 * slot {@code p % ring}. This is the same scheme as the target model's sliding layers.
 *
 * @author Haifeng Li
 */
final class DraftRing {
    private DraftRing() {
    }

    /**
     * The slots of a sliding layer's ring.
     *
     * @param window the sliding window of the draft layer.
     * @param block  the draft block size.
     * @return the number of slots.
     */
    static int rows(int window, int block) {
        return window + block + 8;
    }

    /**
     * How many leading rows of a write of {@code n} consecutive positions the ring cannot keep: only the last {@code ring}
     * of them survive (and the older ones are never read), so they are not computed or written at all.
     *
     * @param n    rows to write.
     * @param ring slots of the ring.
     * @return rows to skip, {@code >= 0}.
     */
    static int skip(int n, int ring) {
        return Math.max(0, n - ring);
    }

    /**
     * The slot of each of {@code n} consecutive positions.
     *
     * @param pos0 the first position.
     * @param n    positions, at most {@code ring} (the slots must be distinct).
     * @param ring slots of the ring.
     * @return the slots, in position order.
     */
    static long[] slots(int pos0, int n, int ring) {
        if (n > ring) {
            throw new IllegalArgumentException(n + " positions do not fit a ring of " + ring);
        }
        long[] slot = new long[n];
        for (int i = 0; i < n; i++) {
            slot[i] = (long) (pos0 + i) % ring;
        }
        return slot;
    }
}
