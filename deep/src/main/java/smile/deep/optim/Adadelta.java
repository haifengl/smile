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
 * Adadelta, as {@code torch.optim.Adadelta}. Options: lr, rho, eps, weight_decay.
 *
 * @author Haifeng Li
 */
public class Adadelta extends SlotOptimizer {
    /**
     * Constructor.
     * @param groups the parameter groups.
     */
    public Adadelta(List<ParamGroup> groups) {
        super(groups, defaults());
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1.0);
        options.put("rho", 0.9);
        options.put("eps", 1E-6);
        options.put("weight_decay", 0.0);
        return options;
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        double rho = group.get("rho");
        double eps = group.get("eps");
        double decay = group.get("weight_decay");
        Tensor[] g = decay == 0 ? grads : Foreach.add(grads, params, decay);
        Tensor[] square = slot(states, "square_avg", params, Slots::zeros);
        Tensor[] accumulated = slot(states, "acc_delta", params, Slots::zeros);
        Foreach.mul_(square, rho);
        Foreach.addcmul_(square, g, g, 1 - rho);
        Tensor[] std = Foreach.sqrt(Foreach.addScalar(square, eps));
        Tensor[] delta = Foreach.sqrt(Foreach.addScalar(accumulated, eps));
        Foreach.div_(delta, std);
        Foreach.mul_(delta, g);
        Foreach.mul_(accumulated, rho);
        Foreach.addcmul_(accumulated, delta, delta, 1 - rho);
        Foreach.add_(params, delta, -group.get("lr"));
    }
}
