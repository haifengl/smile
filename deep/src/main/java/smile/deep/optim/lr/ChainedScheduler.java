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

import java.util.List;
import smile.deep.Optimizer;

/**
 * Applies several schedulers of an optimizer at every step, one after another, so that their factors multiply. The
 * schedulers are created first, in the same order.
 *
 * @author Haifeng Li
 */
public class ChainedScheduler extends Composite {
    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param schedulers the schedulers.
     */
    public ChainedScheduler(Optimizer optimizer, List<? extends LRScheduler> schedulers) {
        super(optimizer, schedulers);
        lastEpoch = 0;
    }

    @Override
    public void step() {
        schedulers.forEach(LRScheduler::step);
        lastEpoch++;
        record();
    }
}
