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
 * NAdam, as {@code torch.optim.NAdam}. Options: lr, beta1, beta2, eps, weight_decay, momentum_decay,
 * decoupled_weight_decay.
 *
 * @author Haifeng Li
 */
public class NAdam extends SlotOptimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public NAdam(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 2E-3);
        options.put("beta1", 0.9);
        options.put("beta2", 0.999);
        options.put("eps", 1E-8);
        options.put("weight_decay", 0.0);
        options.put("momentum_decay", 4E-3);
        options.put("decoupled_weight_decay", 0.0);
        return options;
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double lr = group.get("lr");
        double beta1 = group.get("beta1");
        double beta2 = group.get("beta2");
        double decay = group.get("weight_decay");
        double momentumDecay = group.get("momentum_decay");
        Tensor[] g = grads;
        if (decay != 0) {
            if (group.get("decoupled_weight_decay") != 0) {
                Foreach.mul_(params, 1 - lr * decay);
            } else {
                g = Foreach.add(grads, params, decay);
            }
        }
        double mu = beta1 * (1 - 0.5 * Math.pow(0.96, step * momentumDecay));
        double muNext = beta1 * (1 - 0.5 * Math.pow(0.96, (step + 1) * momentumDecay));
        // the states of a bucket hold the same product
        double product = states[0].value("mu_product", 1) * mu;
        for (State state : states) state.set("mu_product", product);
        Tensor[] average = slot(states, "exp_avg", params, Slots::zeros);
        Tensor[] square = slot(states, "exp_avg_sq", params, Slots::zeros);
        Foreach.lerp_(average, g, 1 - beta1);
        Foreach.mul_(square, beta2);
        Foreach.addcmul_(square, g, g, 1 - beta2);
        Tensor[] denominator = Foreach.sqrt(square);
        Foreach.div_(denominator, Math.sqrt(1 - Math.pow(beta2, step)));
        Foreach.addScalar_(denominator, group.get("eps"));
        Foreach.addcdiv_(params, g, denominator, -lr * (1 - mu) / (1 - product));
        Foreach.addcdiv_(params, average, denominator, -lr * muNext / (1 - product * muNext));
    }
}
