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
 * A dataset that yields mini-batches. Each call of {@link #iterator()} passes
 * once over the data (an epoch). The caller closes the batches that it gets.
 *
 * @param <B> the batch type.
 *
 * @author Haifeng Li
 */
public interface BatchDataset<B extends Batch> extends Iterable<B>, AutoCloseable {
    /**
     * Returns the number of samples (not of batches).
     * @return the number of samples.
     */
    long size();

    @Override
    void close();
}
