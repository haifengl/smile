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
 * The continuously differentiable exponential rectifier.
 *
 * @author Haifeng Li
 */
public class CELU extends ActivationFunction {
    /** The saturation value of the negative part. */
    private final double alpha;

    /**
     * Constructor with the default parameters.
     */
    public CELU() {
        this(1);
    }

    /**
     * Constructor.
     * @param alpha the saturation value of the negative part.
     */
    public CELU(double alpha) {
        super("CELU", false);
        this.alpha = alpha;
    }

    @Override
    public Tensor forward(Tensor input) {
        return Aten.oneGrad(AtenOps.CELU, input, alpha);
    }
}
