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
package smile.deep;

import smile.deep.tensor.Tensor;

/**
 * How the losses of the elements of a batch are combined.
 *
 * @author Haifeng Li
 */
public enum Reduction {
    /** The loss of every element. */
    NONE,
    /** The mean. */
    MEAN,
    /** The sum. */
    SUM;

    /** Returns the code of {@code at::Reduction}. */
    int code() {
        return ordinal();
    }

    /** Reduces a tensor of losses. */
    Tensor apply(Tensor losses) {
        return switch (this) {
            case NONE -> losses;
            case MEAN -> {
                try (losses) {
                    yield losses.mean();
                }
            }
            case SUM -> {
                try (losses) {
                    yield losses.sum();
                }
            }
        };
    }
}
