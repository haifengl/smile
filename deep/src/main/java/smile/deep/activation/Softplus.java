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
 * The smooth rectifier log(1 + exp(beta x)) / beta.
 *
 * @author Haifeng Li
 */
public class Softplus extends ActivationFunction {
    /** The sharpness. */
    private final double beta;
    /** The threshold. */
    private final double threshold;

    /**
     * Constructor with the default parameters.
     */
    public Softplus() {
        this(1, 20);
    }

    /**
     * Constructor.
     * @param beta the sharpness.
     * @param threshold above beta x of this value the function is linear.
     */
    public Softplus(double beta, double threshold) {
        super("Softplus", false);
        this.beta = beta;
        this.threshold = threshold;
    }

    @Override
    public Tensor forward(Tensor input) {
        return Aten.oneGrad(AtenOps.SOFTPLUS, input, beta, threshold);
    }
}
