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
package smile.deep.optim.lr;

import smile.deep.Optimizer;

/**
 * Multiplies the rates by gamma at every step.
 *
 * @author Haifeng Li
 */
public class ExponentialLR extends LRScheduler {
    private final double gamma;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param gamma the decay factor.
     */
    public ExponentialLR(Optimizer optimizer, double gamma) {
        super(optimizer, StepUnit.EPOCH);
        this.gamma = gamma;
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        return initial ? current() : scaled(gamma);
    }

    @Override
    protected double[] closedForm(long epoch) {
        return base(Math.pow(gamma, epoch));
    }
}
