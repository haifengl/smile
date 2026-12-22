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

import java.util.List;

/**
 * Combines samples into a mini-batch.
 *
 * @param <T> the sample type.
 * @param <B> the batch type.
 *
 * @author Haifeng Li
 */
@FunctionalInterface
public interface Collate<T, B extends Batch> {
    /**
     * Returns the batch of the samples. The samples are handed over: if they
     * hold native memory that the batch doesn't keep, release it here.
     *
     * @param samples the samples in the order of the batch.
     * @return the batch.
     */
    B collate(List<T> samples);
}
