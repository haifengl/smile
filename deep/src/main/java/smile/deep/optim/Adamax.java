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
 * Adamax, as {@code torch.optim.Adamax}. Options: lr, beta1, beta2, eps, weight_decay.
 *
 * @author Haifeng Li
 */
public class Adamax extends SlotOptimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public Adamax(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 2E-3);
        options.put("beta1", 0.9);
        options.put("beta2", 0.999);
        options.put("eps", 1E-8);
        options.put("weight_decay", 0.0);
        return options;
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double beta1 = group.get("beta1");
        double decay = group.get("weight_decay");
        Tensor[] g = decay == 0 ? grads : Foreach.add(grads, params, decay);
        Tensor[] average = slot(states, "exp_avg", params, Slots::zeros);
        Tensor[] infinity = slot(states, "exp_inf", params, Slots::zeros);
        Foreach.lerp_(average, g, 1 - beta1);
        Foreach.mul_(infinity, group.get("beta2"));
        Tensor[] magnitude = Foreach.abs(g);
        Foreach.addScalar_(magnitude, group.get("eps"));
        Foreach.maximum_(infinity, magnitude);
        Foreach.addcdiv_(params, average, infinity, -group.get("lr") / (1 - Math.pow(beta1, step)));
    }
}
