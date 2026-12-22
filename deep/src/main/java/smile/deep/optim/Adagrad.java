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
 * Adagrad, as {@code torch.optim.Adagrad}. Options: lr, lr_decay, weight_decay, initial_accumulator_value, eps.
 *
 * @author Haifeng Li
 */
public class Adagrad extends SlotOptimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public Adagrad(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1E-2);
        options.put("lr_decay", 0.0);
        options.put("weight_decay", 0.0);
        options.put("initial_accumulator_value", 0.0);
        options.put("eps", 1E-10);
        return options;
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double decay = group.get("weight_decay");
        Tensor[] g = decay == 0 ? grads : Foreach.add(grads, params, decay);
        double initial = group.get("initial_accumulator_value");
        Tensor[] sum = slot(states, "sum", params, p -> {
            Tensor t = Slots.zeros(p);
            if (initial != 0) Foreach.addScalar_(new Tensor[]{t}, initial);
            return t;
        });
        Foreach.addcmul_(sum, g, g, 1);
        Tensor[] std = Foreach.sqrt(sum);
        Foreach.addScalar_(std, group.get("eps"));
        double rate = group.get("lr") / (1 + (step - 1) * group.get("lr_decay"));
        Foreach.addcdiv_(params, g, std, -rate);
    }
}
