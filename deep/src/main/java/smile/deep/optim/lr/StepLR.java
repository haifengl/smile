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
 * Multiplies the rates by gamma every stepSize steps.
 *
 * @author Haifeng Li
 */
public class StepLR extends LRScheduler {
    private final int stepSize;
    private final double gamma;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param stepSize the period of the decay.
     * @param gamma the decay factor.
     */
    public StepLR(Optimizer optimizer, int stepSize, double gamma) {
        super(optimizer, StepUnit.EPOCH);
        if (!(stepSize > 0)) throw new IllegalArgumentException("stepSize must be positive");
        this.stepSize = stepSize;
        this.gamma = gamma;
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        return epoch == 0 || epoch % stepSize != 0 ? current() : scaled(gamma);
    }

    @Override
    protected double[] closedForm(long epoch) {
        return base(Math.pow(gamma, epoch / stepSize));
    }
}
