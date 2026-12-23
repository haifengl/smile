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
 * Clamps to a range.
 *
 * @author Haifeng Li
 */
public class Hardtanh extends ActivationFunction {
    /** The lower bound. */
    private final double min;
    /** The upper bound. */
    private final double max;

    /**
     * Constructor with the default parameters.
     */
    public Hardtanh() {
        this(-1, 1);
    }

    /**
     * Constructor.
     * @param min the lower bound.
     * @param max the upper bound.
     */
    public Hardtanh(double min, double max) {
        super("Hardtanh", false);
        this.min = min;
        this.max = max;
    }

    @Override
    public Tensor forward(Tensor input) {
        return Aten.oneGrad(AtenOps.HARDTANH, input, min, max);
    }
}
