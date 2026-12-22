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
 * Samples that can only be read in order, such as the lines of a large file or
 * records arriving from a service. Each iterator is one pass over the data.
 * An iterator that is {@link AutoCloseable} is closed when it is exhausted.
 *
 * @param <T> the sample type.
 *
 * @author Haifeng Li
 */
@FunctionalInterface
public interface StreamSource<T> extends Iterable<T> {
    /**
     * Returns the number of samples.
     * @return the number of samples, or -1 if unknown.
     */
    default long size() {
        return -1;
    }
}
