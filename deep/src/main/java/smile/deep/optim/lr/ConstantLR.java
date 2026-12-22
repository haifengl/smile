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
 * Scales the rates by a factor for the first totalIters steps.
 *
 * @author Haifeng Li
 */
public class ConstantLR extends LRScheduler {
    private final double factor;
    private final int totalIters;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param factor the factor, in (0, 1].
     * @param totalIters the number of scaled steps.
     */
    public ConstantLR(Optimizer optimizer, double factor, int totalIters) {
        super(optimizer, StepUnit.EPOCH);
        if (!(factor > 0 && factor <= 1)) throw new IllegalArgumentException("factor must be in (0, 1]");
        this.factor = factor;
        this.totalIters = totalIters;
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        if (epoch == 0) return scaled(factor);
        return epoch != totalIters ? current() : scaled(1.0 / factor);
    }

    @Override
    protected double[] closedForm(long epoch) {
        return base(factor + (epoch >= totalIters ? 1 - factor : 0));
    }
}
