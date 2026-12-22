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
 * Decays the rates to zero in totalIters steps along a polynomial.
 *
 * @author Haifeng Li
 */
public class PolynomialLR extends LRScheduler {
    private final int totalIters;
    private final double power;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param totalIters the number of steps of the decay.
     * @param power the power of the polynomial.
     */
    public PolynomialLR(Optimizer optimizer, int totalIters, double power) {
        super(optimizer, StepUnit.EPOCH);
        if (!(totalIters > 0)) throw new IllegalArgumentException("totalIters must be positive");
        this.totalIters = totalIters;
        this.power = power;
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        if (initial || epoch > totalIters) return current();
        double factor = (1.0 - (double) epoch / totalIters) / (1.0 - (double) (epoch - 1) / totalIters);
        return scaled(Math.pow(factor, power));
    }

    @Override
    protected double[] closedForm(long epoch) {
        return base(Math.pow(1.0 - (double) Math.min(totalIters, epoch) / totalIters, power));
    }
}
