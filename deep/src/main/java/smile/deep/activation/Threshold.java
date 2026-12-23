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
 * Replaces the values not above a threshold.
 *
 * @author Haifeng Li
 */
public class Threshold extends ActivationFunction {
    /** The threshold. */
    private final double threshold;
    /** The replacement value. */
    private final double value;

    /**
     * Constructor.
     * @param threshold the threshold.
     * @param value the replacement.
     */
    public Threshold(double threshold, double value) {
        super("Threshold", false);
        this.threshold = threshold;
        this.value = value;
    }

    @Override
    public Tensor forward(Tensor input) {
        return Aten.oneGrad(AtenOps.THRESHOLD, input, threshold, value);
    }
}
