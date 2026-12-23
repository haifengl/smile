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
package smile.deep.activation;

import smile.deep.tensor.Tensor;

/**
 * The softmax of the negated input.
 *
 * @author Haifeng Li
 */
public class Softmin extends ActivationFunction {
    /** The dimension that sums to one. */
    private final int dim;

    /**
     * Constructor.
     * @param dim the dimension that sums to one.
     */
    public Softmin(int dim) {
        super("Softmin", false);
        this.dim = dim;
    }

    @Override
    public Tensor forward(Tensor input) {
        return input.mul(-1.0).softmax(dim);
    }
}
