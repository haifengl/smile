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
import smile.deep.tensor.Tensor;

/**
 * Lion (Chen et al., "Symbolic Discovery of Optimization Algorithms", 2023): the parameters move by the sign of an
 * interpolation of the momentum and the gradient, with decoupled weight decay. PyTorch has no counterpart. Options:
 * lr, beta1 (of that interpolation), beta2 (of the momentum), weight_decay.
 *
 * @author Haifeng Li
 */
public class Lion extends SlotOptimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public Lion(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1E-4);
        options.put("beta1", 0.9);
        options.put("beta2", 0.99);
        options.put("weight_decay", 0.0);
        return options;
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double lr = group.get("lr");
        double beta1 = group.get("beta1");
        double beta2 = group.get("beta2");
        double decay = group.get("weight_decay");
        if (decay != 0) Foreach.mul_(params, 1 - lr * decay);
        Tensor[] momentum = slot(states, "exp_avg", params, Slots::zeros);
        Tensor[] update = Foreach.mul(momentum, beta1);
        Foreach.add_(update, grads, 1 - beta1);
        Foreach.add_(params, Foreach.sign(update), -lr);
        Foreach.mul_(momentum, beta2);
        Foreach.add_(momentum, grads, 1 - beta2);
    }
}
