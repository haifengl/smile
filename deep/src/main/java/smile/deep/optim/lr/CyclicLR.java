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
 * Cycles the rates between a base and a maximum (Smith, 2017), while momentum, or beta1, moves the other way.
 *
 * @author Haifeng Li
 */
public class CyclicLR extends LRScheduler {
    /** How the amplitude changes from cycle to cycle. */
    public enum Mode {
        /** Constant amplitude. */
        TRIANGULAR,
        /** The amplitude halves every cycle. */
        TRIANGULAR2,
        /** The amplitude is scaled by gamma to the power of the step number. */
        EXP_RANGE
    }

    private final double totalSize;
    private final double stepRatio;
    private final Mode mode;
    private final double gamma;
    private final double[] maxLrs;
    private final double[] baseMomentum;
    private final double[] maxMomentum;

    private CyclicLR(Builder builder) {
        super(builder.optimizer, StepUnit.BATCH);
        double up = builder.stepSizeUp;
        double down = builder.stepSizeDown > 0 ? builder.stepSizeDown : up;
        this.totalSize = up + down;
        this.stepRatio = up / totalSize;
        this.mode = builder.mode;
        this.gamma = builder.gamma;
        this.baseLrs = perGroup(optimizer, builder.baseLr, "baseLr");
        this.maxLrs = perGroup(optimizer, builder.maxLr, "maxLr");
        if (builder.cycleMomentum) {
            baseMomentum = perGroup(optimizer, builder.baseMomentum, "baseMomentum");
            maxMomentum = perGroup(optimizer, builder.maxMomentum, "maxMomentum");
        } else {
            baseMomentum = maxMomentum = null;
        }
        start();
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        double cycle = Math.floor(1 + epoch / totalSize);
        double x = 1.0 + epoch / totalSize - cycle;
        double position = x <= stepRatio ? x / stepRatio : (x - 1) / (stepRatio - 1);
        double amplitude = switch (mode) {
            case TRIANGULAR -> 1;
            case TRIANGULAR2 -> 1 / Math.pow(2, cycle - 1);
            case EXP_RANGE -> Math.pow(gamma, epoch);
        };
        double[] rates = new double[baseLrs.length];
        for (int g = 0; g < rates.length; g++) {
            rates[g] = baseLrs[g] + (maxLrs[g] - baseLrs[g]) * position * amplitude;
            if (maxMomentum != null) {
                var group = optimizer.paramGroups().get(g);
                group.set(Momentum.name(group), maxMomentum[g] - (maxMomentum[g] - baseMomentum[g]) * position * amplitude);
            }
        }
        return rates;
    }

    /**
     * Returns a builder.
     * @param optimizer the optimizer to schedule.
     * @param baseLr the lowest rate.
     * @param maxLr the highest rate.
     * @return the builder.
     */
    public static Builder builder(Optimizer optimizer, double baseLr, double maxLr) {
        return new Builder(optimizer, new double[]{baseLr}, new double[]{maxLr});
    }

    /**
     * Returns a builder with rates per group.
     * @param optimizer the optimizer to schedule.
     * @param baseLr the lowest rate of each group.
     * @param maxLr the highest rate of each group.
     * @return the builder.
     */
    public static Builder builder(Optimizer optimizer, double[] baseLr, double[] maxLr) {
        return new Builder(optimizer, baseLr.clone(), maxLr.clone());
    }

    /** The options of {@link CyclicLR}, with the defaults of PyTorch. */
    public static final class Builder {
        private final Optimizer optimizer;
        private final double[] baseLr;
        private final double[] maxLr;
        private int stepSizeUp = 2000;
        private int stepSizeDown = 0;
        private Mode mode = Mode.TRIANGULAR;
        private double gamma = 1.0;
        private boolean cycleMomentum = true;
        private double[] baseMomentum = {0.8};
        private double[] maxMomentum = {0.9};

        private Builder(Optimizer optimizer, double[] baseLr, double[] maxLr) {
            this.optimizer = optimizer;
            this.baseLr = baseLr;
            this.maxLr = maxLr;
        }

        /**
         * Sets the lengths of the rising and falling halves of a cycle.
         * @param up the number of rising steps.
         * @param down the number of falling steps.
         * @return this builder.
         */
        public Builder stepSize(int up, int down) {
            if (up <= 0 || down <= 0) throw new IllegalArgumentException("Step sizes must be positive");
            stepSizeUp = up;
            stepSizeDown = down;
            return this;
        }

        /**
         * Sets how the amplitude changes.
         * @param value the mode.
         * @return this builder.
         */
        public Builder mode(Mode value) {
            mode = value;
            return this;
        }

        /**
         * Sets the decay of the amplitude in {@link Mode#EXP_RANGE}.
         * @param value the factor per step.
         * @return this builder.
         */
        public Builder gamma(double value) {
            gamma = value;
            return this;
        }

        /**
         * Sets whether momentum, or beta1, is cycled.
         * @param value true to cycle it.
         * @return this builder.
         */
        public Builder cycleMomentum(boolean value) {
            cycleMomentum = value;
            return this;
        }

        /**
         * Sets the range of momentum.
         * @param base the lowest value.
         * @param max the highest value.
         * @return this builder.
         */
        public Builder momentum(double base, double max) {
            baseMomentum = new double[]{base};
            maxMomentum = new double[]{max};
            return this;
        }

        /**
         * Creates the scheduler.
         * @return the scheduler.
         */
        public CyclicLR build() {
            return new CyclicLR(this);
        }
    }
}
