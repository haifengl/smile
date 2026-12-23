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
import smile.torch.Aten;
import smile.torch.AtenOps;

/**
 * A rectifier with a learned slope for negative values.
 *
 * @author Haifeng Li
 */
public class PReLULayer extends LayerBlock {
    private final Tensor weight;

    /**
     * One shared slope, initially 0.25.
     */
    public PReLULayer() {
        this(1, 0.25);
    }

    /**
     * Constructor.
     * @param parameters 1 for a shared slope, or the number of channels.
     * @param init the initial slope.
     */
    public PReLULayer(int parameters, double init) {
        super("PReLU");
        this.weight = addParameter("weight", Tensor.ones(parameters).mul_(init));
    }

    @Override
    public Tensor forward(Tensor input) {
        return Aten.oneGrad(AtenOps.PRELU, input, weight);
    }
}
