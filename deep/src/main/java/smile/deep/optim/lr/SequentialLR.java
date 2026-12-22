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

import java.util.Arrays;
import java.util.List;
import smile.deep.Optimizer;

/**
 * Uses one scheduler after another. The i-th milestone is the step at which scheduler i+1 takes over, starting from
 * its own step 0.
 *
 * @author Haifeng Li
 */
public class SequentialLR extends Composite {
    private final int[] milestones;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param schedulers the schedulers, in the order of use.
     * @param milestones the switching steps, one fewer than the schedulers, in increasing order.
     */
    public SequentialLR(Optimizer optimizer, List<? extends LRScheduler> schedulers, int... milestones) {
        super(optimizer, schedulers);
        if (milestones.length != schedulers.size() - 1) {
            throw new IllegalArgumentException("Need one milestone fewer than schedulers");
        }
        this.milestones = milestones.clone();
        // Undo what the schedulers did when they were created, and repeat it for the first one.
        apply(baseLrs);
        this.schedulers.forEach(LRScheduler::rewind);
        lastEpoch = 0;
        this.schedulers.get(active(0)).start();
        record();
    }

    /** The number of milestones at or before a step. */
    private int active(long epoch) {
        return (int) Arrays.stream(milestones).filter(m -> m <= epoch).count();
    }

    @Override
    public void step() {
        lastEpoch++;
        int i = active(lastEpoch);
        if (i > 0 && milestones[i - 1] == lastEpoch) {
            schedulers.get(i).restart();
        } else {
            schedulers.get(i).step();
        }
        record();
    }
}
