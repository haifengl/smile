/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep;

import smile.deep.tensor.Tensor;

/**
 * A loss of more than two tensors, such as a ranking or a sequence loss.
 *
 * @author Haifeng Li
 */
@FunctionalInterface
public interface MultiLoss {
    /**
     * Returns the loss.
     * @param inputs the tensors, in the order that the factory documents.
     * @return the loss.
     */
    Tensor apply(Tensor... inputs);
}
