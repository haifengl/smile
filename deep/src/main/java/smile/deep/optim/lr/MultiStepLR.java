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
 * Multiplies the rates by gamma at each milestone.
 *
 * @author Haifeng Li
 */
public class MultiStepLR extends LRScheduler {
    private final int[] milestones;
    private final double gamma;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param gamma the decay factor.
     * @param milestones the step numbers at which to decay, in increasing order.
     */
    public MultiStepLR(Optimizer optimizer, double gamma, int... milestones) {
        super(optimizer, StepUnit.EPOCH);
        this.gamma = gamma;
        this.milestones = milestones.clone();
        java.util.Arrays.sort(this.milestones);
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        long hits = java.util.Arrays.stream(milestones).filter(m -> m == epoch).count();
        return hits == 0 ? current() : scaled(Math.pow(gamma, hits));
    }

    @Override
    protected double[] closedForm(long epoch) {
        return base(Math.pow(gamma, java.util.Arrays.stream(milestones).filter(m -> m <= epoch).count()));
    }
}
