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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.Optimizer;
import smile.deep.tensor.Tensor;

/**
 * Stochastic gradient descent, as {@code torch.optim.SGD}. Options: lr, momentum, dampening, weight_decay,
 * nesterov.
 *
 * @author Haifeng Li
 */
public class SGD extends Optimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public SGD(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1E-3);
        options.put("momentum", 0.0);
        options.put("dampening", 0.0);
        options.put("weight_decay", 0.0);
        options.put("nesterov", 0.0);
        return options;
    }

    private static Tensor[] slot(State[] states, String name, Tensor[] like, java.util.function.UnaryOperator<Tensor> init) {
        return Slots.of(new Slots.Access() {
            @Override public Tensor get(int i) { return states[i].get(name); }
            @Override public Tensor put(int i, Tensor t) { return states[i].put(name, t); }
        }, like, init);
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double momentum = group.get("momentum");
        double decay = group.get("weight_decay");
        Tensor[] g = decay == 0 ? grads : Foreach.add(grads, params, decay);
        if (momentum != 0) {
            boolean first = states[0].get("momentum_buffer") == null;
            Tensor[] buffer = slot(states, "momentum_buffer", g, Slots::copy);
            if (!first) {
                Foreach.mul_(buffer, momentum);
                Foreach.add_(buffer, g, 1 - group.get("dampening"));
            }
            g = group.get("nesterov") != 0 ? Foreach.add(g, buffer, momentum) : buffer;
        }
        Foreach.add_(params, g, -group.get("lr"));
    }
}
