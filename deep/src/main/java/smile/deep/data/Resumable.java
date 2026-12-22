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
package smile.deep.data;

/**
 * A dataset whose position can be saved and restored.
 *
 * @author Haifeng Li
 */
public interface Resumable {
    /**
     * Returns the position after the last batch of the latest iterator.
     * @return the position.
     */
    DataLoaderState state();

    /**
     * Restores a position. The next iterator starts there, and yields the rest
     * of that epoch.
     *
     * @param state a position saved from a loader over the same source with
     *              the same batch size and sampler.
     */
    void restore(DataLoaderState state);
}
