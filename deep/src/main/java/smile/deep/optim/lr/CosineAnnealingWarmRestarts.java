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
import java.util.Map;
import smile.deep.Optimizer;

/**
 * Anneals the rates to etaMin along a cosine and then restarts from the initial rates. The first cycle has t0 steps,
 * and each cycle after it is tMult times as long as the one before.
 *
 * @author Haifeng Li
 */
public class CosineAnnealingWarmRestarts extends LRScheduler {
    private final int t0;
    private final int tMult;
    private final double etaMin;
    /** The length of the current cycle and the position in it. */
    private long period;
    private long position;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param t0 the length of the first cycle.
     * @param tMult the growth factor of the cycles, at least 1.
     * @param etaMin the lowest rate.
     */
    public CosineAnnealingWarmRestarts(Optimizer optimizer, int t0, int tMult, double etaMin) {
        super(optimizer, StepUnit.EPOCH);
        if (t0 <= 0 || tMult < 1) throw new IllegalArgumentException("Need t0 > 0 and tMult >= 1");
        this.t0 = t0;
        this.tMult = tMult;
        this.etaMin = etaMin;
        start();
    }

    @Override
    protected void advance(long epoch) {
        if (epoch == 0) {
            period = t0;
            position = 0;
        } else if (++position >= period) {
            position %= period;
            period *= tMult;
        }
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        double cosine = (1 + Math.cos(Math.PI * position / period)) / 2;
        return Arrays.stream(baseLrs).map(lr -> etaMin + (lr - etaMin) * cosine).toArray();
    }

    @Override
    protected void save(Map<String, String> state) {
        state.put("period", Long.toString(period));
        state.put("position", Long.toString(position));
    }

    @Override
    protected void load(Map<String, String> state) {
        period = Long.parseLong(state.get("period"));
        position = Long.parseLong(state.get("position"));
    }
}
