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
package smile.deep.layer;

import smile.deep.tensor.Tensor;
import smile.deep.Functional;
import smile.deep.Functional.Padding;

/**
 * Divides each value by the activity of the neighboring channels.
 *
 * @author Haifeng Li
 */
public class LocalResponseNormLayer extends FunctionalLayer {
    /**
     * Constructor.
     * @param size the number of neighboring channels.
     * @param alpha the multiplier.
     * @param beta the exponent.
     * @param k the additive constant.
     */
    public LocalResponseNormLayer(int size, double alpha, double beta, double k) {
        super("LocalResponseNorm", x -> localResponseNorm(x, size, alpha, beta, k));
    }

    /**
     * Uses alpha 1E-4, beta 0.75 and k 1.
     * @param size the number of neighboring channels.
     */
    public LocalResponseNormLayer(int size) {
        this(size, 1E-4, 0.75, 1);
    }

    private static Tensor localResponseNorm(Tensor x, int size, double alpha, double beta, double k) {
        long[] shape = x.shape();
        Tensor squares = x.mul(x).view(shape[0], 1, shape[1], -1);
        Tensor padded = Functional.pad(squares, new long[] {0, 0, size / 2, (size - 1) / 2}, Padding.CONSTANT, 0);
        Tensor mean = Functional.avgPool2d(padded, new long[] {size, 1}, new long[] {1, 1}, new long[] {0, 0}, false, true);
        return x.div(mean.view(shape).mul(alpha).add(k).pow(beta));
    }
}
