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
 * Changes the factor on the rates linearly from startFactor to endFactor, e.g. to warm up.
 *
 * @author Haifeng Li
 */
public class LinearLR extends LRScheduler {
    private final double startFactor;
    private final double endFactor;
    private final int totalIters;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param startFactor the factor at step 0, in (0, 1].
     * @param endFactor the final factor, in [0, 1].
     * @param totalIters the number of steps of the change.
     */
    public LinearLR(Optimizer optimizer, double startFactor, double endFactor, int totalIters) {
        super(optimizer, StepUnit.EPOCH);
        if (!(startFactor > 0 && startFactor <= 1)) throw new IllegalArgumentException("startFactor must be in (0, 1]");
        if (!(endFactor >= 0 && endFactor <= 1)) throw new IllegalArgumentException("endFactor must be in [0, 1]");
        if (!(totalIters > 0)) throw new IllegalArgumentException("totalIters must be positive");
        this.startFactor = startFactor;
        this.endFactor = endFactor;
        this.totalIters = totalIters;
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        if (epoch == 0) return scaled(startFactor);
        if (initial || epoch > totalIters) return current();
        return scaled(1.0 + (endFactor - startFactor) / (totalIters * startFactor + (epoch - 1) * (endFactor - startFactor)));
    }

    @Override
    protected double[] closedForm(long epoch) {
        return base(startFactor + (endFactor - startFactor) * Math.min(totalIters, epoch) / totalIters);
    }
}
