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
 * A byte budget shared by the draft contexts of all requests of a sharded Inkling model. A draft context costs a fixed
 * number of bytes per token on the draft's GPU, so instead of capping every request at the same short length the model
 * lets one request have a long draft context as long as the total stays within the budget; a request that does not fit
 * decodes without a draft.
 *
 * @author Haifeng Li
 */
final class DraftBudget {
    private final long limit;
    private long used;

    /**
     * Constructor.
     *
     * @param limitBytes the most bytes all draft contexts may hold together.
     */
    DraftBudget(long limitBytes) {
        this.limit = Math.max(0, limitBytes);
    }

    /**
     * Reserves bytes if they fit.
     *
     * @param bytes the bytes wanted ({@code >= 0}).
     * @return {@code true} if reserved, {@code false} (nothing reserved) if the budget would be exceeded.
     */
    synchronized boolean tryReserve(long bytes) {
        if (bytes < 0 || used + bytes > limit) {
            return false;
        }
        used += bytes;
        return true;
    }

    /**
     * Returns reserved bytes.
     *
     * @param bytes the bytes to give back ({@code >= 0}).
     */
    synchronized void release(long bytes) {
        used = Math.max(0, used - Math.max(0, bytes));
    }

    /** @return the bytes reserved now. */
    synchronized long used() {
        return used;
    }

    /** @return the budget in bytes. */
    long limit() {
        return limit;
    }
}
