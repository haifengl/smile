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
 * The bilinear form of two inputs. It takes two inputs.
 *
 * @author Haifeng Li
 */
public class BilinearLayer extends LayerBlock {
    private final Tensor weight;
    private final Tensor bias;

    /**
     * Constructor.
     * @param in1 the size of the first input.
     * @param in2 the size of the second input.
     * @param out the size of the output.
     * @param bias whether to add a learnable bias.
     */
    public BilinearLayer(int in1, int in2, int out, boolean bias) {
        super("Bilinear");
        double bound = 1 / Math.sqrt(in1);
        this.weight = addParameter("weight", Tensor.rand(out, in1, in2).mul_(2 * bound).sub_(bound));
        this.bias = bias ? addParameter("bias", Tensor.rand(out).mul_(2 * bound).sub_(bound)) : null;
    }

    /**
     * Forward pass.
     * @param x1 the first input.
     * @param x2 the second input.
     * @return the result.
     */
    public Tensor forward(Tensor x1, Tensor x2) {
        return Functional.bilinear(x1, x2, weight, bias);
    }

    @Override
    public Tensor forward(Tensor input) {
        throw new UnsupportedOperationException("BilinearLayer takes two inputs");
    }
}
