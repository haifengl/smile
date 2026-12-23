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
import smile.torch.Aten;
import smile.torch.AtenOps;

/**
 * A rectifier whose negative slope is random in training and the mean of the range in evaluation.
 *
 * @author Haifeng Li
 */
public class RReLU extends ActivationFunction {
    /** The smallest slope. */
    private final double lower;
    /** The largest slope. */
    private final double upper;

    /**
     * Constructor with the default parameters.
     */
    public RReLU() {
        this(1.0 / 8, 1.0 / 3);
    }

    /**
     * Constructor.
     * @param lower the smallest slope.
     * @param upper the largest slope.
     */
    public RReLU(double lower, double upper) {
        super("RReLU", false);
        this.lower = lower;
        this.upper = upper;
    }

    @Override
    public Tensor forward(Tensor input) {
        return Aten.oneGrad(AtenOps.RRELU, input, lower, upper, isTraining(), null);
    }
}
