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

import smile.deep.Functional;
import smile.deep.tensor.Tensor;

/**
 * A 3d transposed convolution, the gradient of a convolution with respect to its input.
 *
 * @author Haifeng Li
 */
public class ConvTranspose3dLayer extends ConvNdLayer {
    private final long[] stride;
    private final long[] padding;
    private final long[] outputPadding;
    private final long[] dilation;
    private final long groups;

    /**
     * Constructor.
     * @param in the number of input channels.
     * @param out the number of output channels.
     * @param kernel the window size in every dimension.
     * @param stride the upsampling step.
     */
    public ConvTranspose3dLayer(int in, int out, int kernel, int stride) {
        this(in, out, kernel, stride, 0, 0, 1, 1, true);
    }

    /**
     * Constructor.
     * @param in the number of input channels.
     * @param out the number of output channels.
     * @param kernel the window size in every dimension.
     * @param stride the upsampling step.
     * @param padding removed from both sides of the output.
     * @param outputPadding added to one side of the output.
     * @param dilation the spacing of the kernel points.
     * @param groups the number of channel groups, which divides both channel counts.
     * @param bias whether to add a learnable bias.
     */
    public ConvTranspose3dLayer(int in, int out, int kernel, int stride, int padding, int outputPadding,
                                  int dilation, int groups, boolean bias) {
        super("ConvTranspose3d", shape(in, out / groups, 3, kernel), out, bias);
        this.stride = repeat(3, stride);
        this.padding = repeat(3, padding);
        this.outputPadding = repeat(3, outputPadding);
        this.dilation = repeat(3, dilation);
        this.groups = groups;
    }

    @Override
    public Tensor forward(Tensor input) {
        return Functional.convTranspose3d(input, weight, bias, stride, padding, outputPadding, groups, dilation);
    }
}
