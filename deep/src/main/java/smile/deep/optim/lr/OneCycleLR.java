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
 * The one-cycle policy of Smith and Topin: the rate rises from maxLr/divFactor to maxLr and then falls to a much
 * smaller value, while momentum, or beta1, moves the other way. Unlike PyTorch, the rate is never negative.
 *
 * @author Haifeng Li
 */
public class OneCycleLR extends LRScheduler {
    /** A segment of the schedule; rates are 0 (initial), 1 (maximum) or 2 (minimum), momenta 0 (base) or 1 (max). */
    private record Phase(double end, int fromRate, int toRate, int fromMomentum, int toMomentum) {
    }

    private final Phase[] phases;
    private final long totalSteps;
    private final boolean cosine;
    private final double[][] rateBounds;
    private final double[] baseMomentum;
    private final double[] maxMomentum;

    private OneCycleLR(Builder builder) {
        super(builder.optimizer, StepUnit.BATCH);
        this.totalSteps = builder.totalSteps;
        this.cosine = !builder.linear;
        double pct = builder.pctStart;
        phases = builder.threePhase
                ? new Phase[]{new Phase(pct * totalSteps - 1, 0, 1, 1, 0), new Phase(2 * pct * totalSteps - 2, 1, 0, 0, 1),
                        new Phase(totalSteps - 1, 0, 2, 1, 1)}
                : new Phase[]{new Phase(pct * totalSteps - 1, 0, 1, 1, 0), new Phase(totalSteps - 1, 1, 2, 0, 1)};
        double[] maxLr = perGroup(optimizer, builder.maxLr, "maxLr");
        rateBounds = new double[maxLr.length][];
        for (int i = 0; i < maxLr.length; i++) {
            double initial = maxLr[i] / builder.divFactor;
            rateBounds[i] = new double[]{initial, maxLr[i], initial / builder.finalDivFactor};
            optimizer.paramGroups().get(i).setInitialLearningRate(initial);
            baseLrs[i] = initial;
        }
        if (builder.cycleMomentum) {
            baseMomentum = perGroup(optimizer, builder.baseMomentum, "baseMomentum");
            maxMomentum = perGroup(optimizer, builder.maxMomentum, "maxMomentum");
        } else {
            baseMomentum = maxMomentum = null;
        }
        start();
    }

    private double anneal(double from, double to, double pct) {
        return cosine ? to + (from - to) / 2.0 * (Math.cos(Math.PI * pct) + 1) : (to - from) * pct + from;
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        if (epoch > totalSteps) {
            throw new IllegalStateException("Stepped " + epoch + " times, more than totalSteps " + totalSteps);
        }
        double start = 0;
        int i = 0;
        while (i < phases.length - 1 && epoch > phases[i].end()) start = phases[i++].end();
        Phase phase = phases[i];
        double pct = (epoch - start) / (phase.end() - start);
        double[] rates = new double[rateBounds.length];
        for (int g = 0; g < rates.length; g++) {
            // the step after the last one extrapolates, which a linear descent takes below zero
            rates[g] = Math.max(0, anneal(rateBounds[g][phase.fromRate()], rateBounds[g][phase.toRate()], pct));
            if (maxMomentum != null) {
                var group = optimizer.paramGroups().get(g);
                double[] bounds = {baseMomentum[g], maxMomentum[g]};
                group.set(Momentum.name(group), anneal(bounds[phase.fromMomentum()], bounds[phase.toMomentum()], pct));
            }
        }
        return rates;
    }

    /**
     * Returns a builder.
     * @param optimizer the optimizer to schedule.
     * @param totalSteps the number of steps of the cycle.
     * @param maxLr the highest rate, one for all groups or one per group.
     * @return the builder.
     */
    public static Builder builder(Optimizer optimizer, long totalSteps, double... maxLr) {
        return new Builder(optimizer, totalSteps, maxLr);
    }

    /** The options of {@link OneCycleLR}, with the defaults of PyTorch. */
    public static final class Builder {
        private final Optimizer optimizer;
        private final long totalSteps;
        private final double[] maxLr;
        private double pctStart = 0.3;
        private boolean linear = false;
        private boolean cycleMomentum = true;
        private double[] baseMomentum = {0.85};
        private double[] maxMomentum = {0.95};
        private double divFactor = 25;
        private double finalDivFactor = 1E4;
        private boolean threePhase = false;

        private Builder(Optimizer optimizer, long totalSteps, double[] maxLr) {
            if (totalSteps <= 0) throw new IllegalArgumentException("totalSteps must be positive");
            this.optimizer = optimizer;
            this.totalSteps = totalSteps;
            this.maxLr = maxLr.clone();
        }

        /**
         * Sets the fraction of the cycle spent raising the rate.
         * @param value the fraction.
         * @return this builder.
         */
        public Builder pctStart(double value) {
            if (!(value >= 0 && value <= 1)) throw new IllegalArgumentException("pctStart must be in [0, 1]");
            pctStart = value;
            return this;
        }

        /**
         * Anneals linearly rather than along a cosine.
         * @return this builder.
         */
        public Builder linear() {
            linear = true;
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
         * Sets the divisors that give the first and last rates.
         * @param div the first rate is maxLr / div.
         * @param finalDiv the last rate is the first rate / finalDiv.
         * @return this builder.
         */
        public Builder divFactors(double div, double finalDiv) {
            divFactor = div;
            finalDivFactor = finalDiv;
            return this;
        }

        /**
         * Returns to the first rate before the final descent.
         * @return this builder.
         */
        public Builder threePhase() {
            threePhase = true;
            return this;
        }

        /**
         * Creates the scheduler.
         * @return the scheduler.
         */
        public OneCycleLR build() {
            return new OneCycleLR(this);
        }
    }
}
