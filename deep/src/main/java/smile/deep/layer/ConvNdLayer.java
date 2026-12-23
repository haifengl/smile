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

/**
 * The weights of a convolution or a transposed convolution, initialized as PyTorch does.
 *
 * @author Haifeng Li
 */
public abstract class ConvNdLayer extends LayerBlock {
    /** The kernel. */
    protected final Tensor weight;
    /** The bias, or null. */
    protected final Tensor bias;

    /**
     * Constructor.
     * @param name the module name.
     * @param shape the shape of the kernel.
     * @param out the number of output channels.
     * @param bias whether to add a learnable bias.
     */
    ConvNdLayer(String name, long[] shape, long out, boolean bias) {
        super(name);
        long fanIn = 1;
        for (int i = 1; i < shape.length; i++) fanIn *= shape[i];
        double bound = 1 / Math.sqrt(fanIn);
        this.weight = addParameter("weight", uniform(bound, shape));
        this.bias = bias ? addParameter("bias", uniform(bound, out)) : null;
    }

    private static Tensor uniform(double bound, long... shape) {
        return Tensor.rand(shape).mul_(2 * bound).sub_(bound);
    }

    /**
     * Returns the shape of a kernel.
     * @param first the size of the first dimension.
     * @param second the size of the second dimension.
     * @param spatial the number of spatial dimensions.
     * @param kernel the window size in every spatial dimension.
     * @return the shape.
     */
    static long[] shape(long first, long second, int spatial, long kernel) {
        long[] shape = new long[spatial + 2];
        java.util.Arrays.fill(shape, kernel);
        shape[0] = first;
        shape[1] = second;
        return shape;
    }

    /**
     * Returns a value repeated for every spatial dimension.
     * @param spatial the number of spatial dimensions.
     * @param value the value.
     * @return the array.
     */
    static long[] repeat(int spatial, long value) {
        long[] array = new long[spatial];
        java.util.Arrays.fill(array, value);
        return array;
    }
}
