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

import java.util.function.UnaryOperator;
import smile.deep.tensor.Tensor;

/**
 * A layer without weights that applies a function.
 *
 * @author Haifeng Li
 */
public class FunctionalLayer extends LayerBlock {
    private final UnaryOperator<Tensor> function;

    /**
     * Constructor.
     * @param name the module name.
     * @param function the forward pass.
     */
    public FunctionalLayer(String name, UnaryOperator<Tensor> function) {
        super(name);
        this.function = function;
    }

    @Override
    public Tensor forward(Tensor input) {
        return function.apply(input);
    }
}
