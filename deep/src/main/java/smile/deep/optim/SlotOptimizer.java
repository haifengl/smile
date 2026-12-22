/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.optim;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import smile.deep.Optimizer;
import smile.deep.tensor.Tensor;

/** An optimizer whose state is gathered slot by slot across a bucket of parameters. */
abstract class SlotOptimizer extends Optimizer {
    SlotOptimizer(List<ParamGroup> groups, Map<String, Double> defaults) {
        super(groups, defaults);
    }

    static Tensor[] slot(State[] states, String name, Tensor[] like, UnaryOperator<Tensor> init) {
        return Slots.of(new Slots.Access() {
            @Override public Tensor get(int i) { return states[i].get(name); }
            @Override public Tensor put(int i, Tensor t) { return states[i].put(name, t); }
        }, like, init);
    }
}
