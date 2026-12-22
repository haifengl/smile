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
 * Rectified Adam, as {@code torch.optim.RAdam}. Options: lr, beta1, beta2, eps, weight_decay,
 * decoupled_weight_decay.
 *
 * @author Haifeng Li
 */
public class RAdam extends SlotOptimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public RAdam(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1E-3);
        options.put("beta1", 0.9);
        options.put("beta2", 0.999);
        options.put("eps", 1E-8);
        options.put("weight_decay", 0.0);
        options.put("decoupled_weight_decay", 0.0);
        return options;
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double lr = group.get("lr");
        double beta1 = group.get("beta1");
        double beta2 = group.get("beta2");
        double decay = group.get("weight_decay");
        Tensor[] g = grads;
        if (decay != 0) {
            if (group.get("decoupled_weight_decay") != 0) {
                Foreach.mul_(params, 1 - lr * decay);
            } else {
                g = Foreach.add(grads, params, decay);
            }
        }
        Tensor[] average = slot(states, "exp_avg", params, Slots::zeros);
        Tensor[] square = slot(states, "exp_avg_sq", params, Slots::zeros);
        Foreach.lerp_(average, g, 1 - beta1);
        Foreach.mul_(square, beta2);
        Foreach.addcmul_(square, g, g, 1 - beta2);
        double correction1 = 1 - Math.pow(beta1, step);
        double correction2 = 1 - Math.pow(beta2, step);
        double limit = 2 / (1 - beta2) - 1;
        double length = limit - 2 * step * Math.pow(beta2, step) / correction2;
        if (length > 5) {
            double rectification = Math.sqrt((length - 4) * (length - 2) * limit / ((limit - 4) * (limit - 2) * length));
            Tensor[] denominator = Foreach.sqrt(square);
            Foreach.addScalar_(denominator, group.get("eps"));
            Foreach.addcdiv_(params, average, denominator,
                    -lr * rectification * Math.sqrt(correction2) / correction1);
        } else {
            Foreach.add_(params, average, -lr / correction1);
        }
    }
}
