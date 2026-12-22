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
import smile.deep.Optimizer;

/**
 * Anneals the rates to etaMin along a cosine in tMax steps, and back up in the next tMax steps.
 *
 * @author Haifeng Li
 */
public class CosineAnnealingLR extends LRScheduler {
    private final int tMax;
    /** The lowest rate of each group. */
    private final double[] etaMin;

    /**
     * Constructor.
     * @param optimizer the optimizer to schedule.
     * @param tMax the number of steps of half a period.
     * @param etaMin the lowest rate.
     */
    public CosineAnnealingLR(Optimizer optimizer, int tMax, double etaMin) {
        this(optimizer, tMax, perGroup(optimizer, new double[]{etaMin}, "etaMin"));
    }

    private CosineAnnealingLR(Optimizer optimizer, int tMax, double[] etaMin) {
        super(optimizer, StepUnit.EPOCH);
        if (tMax <= 0) throw new IllegalArgumentException("tMax must be positive");
        this.tMax = tMax;
        this.etaMin = etaMin;
        start();
    }

    /** With a lowest rate proportional to the initial rate of each group. */
    static CosineAnnealingLR toRatio(Optimizer optimizer, int tMax, double ratio) {
        double[] etaMin = optimizer.paramGroups().stream().mapToDouble(g -> g.initialLearningRate() * ratio).toArray();
        return new CosineAnnealingLR(optimizer, tMax, etaMin);
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        double[] rates = current();
        if (initial) return rates;
        boolean trough = Math.floorMod(epoch - 1 - tMax, 2L * tMax) == 0;
        for (int i = 0; i < rates.length; i++) {
            if (trough) {
                rates[i] += (baseLrs[i] - etaMin[i]) * (1 - Math.cos(Math.PI / tMax)) / 2;
            } else {
                rates[i] = (1 + Math.cos(Math.PI * epoch / tMax)) / (1 + Math.cos(Math.PI * (epoch - 1) / tMax))
                        * (rates[i] - etaMin[i]) + etaMin[i];
            }
        }
        return rates;
    }

    @Override
    protected double[] closedForm(long epoch) {
        double[] rates = new double[baseLrs.length];
        Arrays.setAll(rates, i -> etaMin[i] + (baseLrs[i] - etaMin[i]) * (1 + Math.cos(Math.PI * epoch / tMax)) / 2);
        return rates;
    }
}
