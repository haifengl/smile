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
 * RMSprop, as {@code torch.optim.RMSprop}. Options: lr, alpha, eps, weight_decay, momentum, centered.
 *
 * @author Haifeng Li
 */
public class RMSprop extends Optimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public RMSprop(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1E-2);
        options.put("alpha", 0.99);
        options.put("eps", 1E-8);
        options.put("weight_decay", 0.0);
        options.put("momentum", 0.0);
        options.put("centered", 0.0);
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
        double lr = group.get("lr");
        double alpha = group.get("alpha");
        double decay = group.get("weight_decay");
        double momentum = group.get("momentum");
        Tensor[] g = decay == 0 ? grads : Foreach.add(grads, params, decay);
        Tensor[] square = slot(states, "square_avg", params, Slots::zeros);
        Foreach.mul_(square, alpha);
        Foreach.addcmul_(square, g, g, 1 - alpha);
        Tensor[] average;
        if (group.get("centered") != 0) {
            Tensor[] mean = slot(states, "grad_avg", params, Slots::zeros);
            // mul_ + add_ as in the C++ optimizer rather than lerp_ as in PyTorch: they differ only by rounding, which
            // centered RMSprop amplifies over many steps.
            Foreach.mul_(mean, alpha);
            Foreach.add_(mean, g, 1 - alpha);
            average = Foreach.sqrt(Foreach.addcmul(square, mean, mean, -1));
        } else {
            average = Foreach.sqrt(square);
        }
        Foreach.addScalar_(average, group.get("eps"));
        if (momentum > 0) {
            Tensor[] buffer = slot(states, "momentum_buffer", params, Slots::zeros);
            Foreach.mul_(buffer, momentum);
            Foreach.addcdiv_(buffer, g, average, 1);
            Foreach.add_(params, buffer, -lr);
        } else {
            Foreach.addcdiv_(params, g, average, -lr);
        }
    }
}
