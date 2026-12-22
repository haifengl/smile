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

import java.util.Map;
import smile.deep.Optimizer;

/**
 * Reduces the rates when a metric stops improving. Step it with {@link #step(double)}.
 *
 * @author Haifeng Li
 */
public class ReduceLROnPlateau extends LRScheduler {
    private final boolean maximize;
    private final double factor;
    private final int patience;
    private final double threshold;
    private final boolean absolute;
    private final int cooldown;
    private final double[] minLrs;
    private final double eps;
    private double best;
    private int badSteps = 0;
    private int cooldownLeft = 0;

    private ReduceLROnPlateau(Builder builder) {
        super(builder.optimizer, StepUnit.EPOCH);
        this.maximize = builder.maximize;
        this.factor = builder.factor;
        this.patience = builder.patience;
        this.threshold = builder.threshold;
        this.absolute = builder.absolute;
        this.cooldown = builder.cooldown;
        this.minLrs = perGroup(optimizer, builder.minLr, "minLr");
        this.eps = builder.eps;
        this.best = maximize ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
        lastEpoch = 0;
    }

    /**
     * Not supported, since the metric is needed.
     * @throws UnsupportedOperationException always.
     */
    @Override
    public void step() {
        throw new UnsupportedOperationException("ReduceLROnPlateau needs a metric: use step(double)");
    }

    @Override
    public void step(double metric) {
        lastEpoch++;
        if (improves(metric)) {
            best = metric;
            badSteps = 0;
        } else {
            badSteps++;
        }
        if (cooldownLeft > 0) {
            cooldownLeft--;
            badSteps = 0;
        }
        if (badSteps > patience) {
            double[] rates = current();
            for (int i = 0; i < rates.length; i++) {
                double reduced = Math.max(rates[i] * factor, minLrs[i]);
                if (rates[i] - reduced > eps) rates[i] = reduced;
            }
            apply(rates);
            cooldownLeft = cooldown;
            badSteps = 0;
        }
        record();
    }

    private boolean improves(double metric) {
        if (absolute) return maximize ? metric > best + threshold : metric < best - threshold;
        return maximize ? metric > best * (1 + threshold) : metric < best * (1 - threshold);
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        return current();
    }

    @Override
    protected void save(Map<String, String> state) {
        state.put("best", Double.toString(best));
        state.put("bad_steps", Integer.toString(badSteps));
        state.put("cooldown_left", Integer.toString(cooldownLeft));
    }

    @Override
    protected void load(Map<String, String> state) {
        best = Double.parseDouble(state.get("best"));
        badSteps = Integer.parseInt(state.get("bad_steps"));
        cooldownLeft = Integer.parseInt(state.get("cooldown_left"));
    }

    /**
     * Returns a builder.
     * @param optimizer the optimizer to schedule.
     * @return the builder.
     */
    public static Builder builder(Optimizer optimizer) {
        return new Builder(optimizer);
    }

    /** The options of {@link ReduceLROnPlateau}, with the defaults of PyTorch. */
    public static final class Builder {
        private final Optimizer optimizer;
        private boolean maximize = false;
        private double factor = 0.1;
        private int patience = 10;
        private double threshold = 1E-4;
        private boolean absolute = false;
        private int cooldown = 0;
        private double[] minLr = {0};
        private double eps = 1E-8;

        private Builder(Optimizer optimizer) {
            this.optimizer = optimizer;
        }

        /**
         * Watches a metric that should grow, such as accuracy, rather than one that should fall.
         * @return this builder.
         */
        public Builder maximize() {
            maximize = true;
            return this;
        }

        /**
         * Sets the factor by which the rates are reduced.
         * @param value the factor, less than 1.
         * @return this builder.
         */
        public Builder factor(double value) {
            if (!(value < 1)) throw new IllegalArgumentException("factor must be less than 1");
            factor = value;
            return this;
        }

        /**
         * Sets the number of steps without improvement that are tolerated.
         * @param value the number of steps.
         * @return this builder.
         */
        public Builder patience(int value) {
            patience = value;
            return this;
        }

        /**
         * Sets by how much the metric has to improve.
         * @param value the threshold.
         * @param isAbsolute true for a difference, false for a fraction of the best value.
         * @return this builder.
         */
        public Builder threshold(double value, boolean isAbsolute) {
            threshold = value;
            absolute = isAbsolute;
            return this;
        }

        /**
         * Sets the number of steps to wait after a reduction.
         * @param value the number of steps.
         * @return this builder.
         */
        public Builder cooldown(int value) {
            cooldown = value;
            return this;
        }

        /**
         * Sets the lowest rates.
         * @param value one for all groups or one per group.
         * @return this builder.
         */
        public Builder minLr(double... value) {
            minLr = value.clone();
            return this;
        }

        /**
         * Sets the smallest change of a rate that is applied.
         * @param value the change.
         * @return this builder.
         */
        public Builder eps(double value) {
            eps = value;
            return this;
        }

        /**
         * Creates the scheduler.
         * @return the scheduler.
         */
        public ReduceLROnPlateau build() {
            return new ReduceLROnPlateau(this);
        }
    }
}
