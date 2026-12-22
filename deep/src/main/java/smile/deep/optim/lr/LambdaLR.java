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

import smile.util.function.TimeFunction;
import smile.deep.Optimizer;

/**
 * Scales the initial rates by a function of the step number. For a function that gives the rate itself, use
 * {@link LRScheduler#schedule}.
 *
 * @author Haifeng Li
 */
public class LambdaLR extends LRScheduler {
    private final TimeFunction factor;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param factor the factor as a function of the step number.
     */
    public LambdaLR(Optimizer optimizer, TimeFunction factor) {
        super(optimizer, StepUnit.EPOCH);
        this.factor = factor;
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        return base(factor.apply(Math.toIntExact(epoch)));
    }
}
