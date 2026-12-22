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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import smile.deep.Optimizer;
import smile.deep.optim.ParamGroup;
import smile.util.function.TimeFunction;

/**
 * Learning rate schedules, as in {@code torch.optim.lr_scheduler}. A scheduler sets the rates of the optimizer groups
 * when it is created, and again at each {@link #step}, which follows the optimizer step. Schedules start from the
 * {@link ParamGroup#initialLearningRate initial learning rate} of each group.
 *
 * <p>{@link #state} holds the position of the schedule. Options that a schedule changes, such as momentum, belong to
 * the optimizer state, so a resumed run loads both.
 *
 * @author Haifeng Li
 */
public abstract class LRScheduler {
    /** The optimizer. */
    protected final Optimizer optimizer;
    private StepUnit unit;
    /** The initial learning rate of each group. */
    protected double[] baseLrs;
    /** The number of the latest step; 0 once the scheduler is created. */
    protected long lastEpoch = -1;
    private double[] lastLrs;

    /**
     * Constructor. Subclasses call {@link #start} once their fields are set.
     * @param optimizer the optimizer to schedule.
     * @param unit how often to step.
     */
    protected LRScheduler(Optimizer optimizer, StepUnit unit) {
        this.optimizer = optimizer;
        this.unit = unit;
        this.baseLrs = optimizer.paramGroups().stream().mapToDouble(ParamGroup::initialLearningRate).toArray();
        this.lastLrs = optimizer.learningRates();
    }

    /**
     * Returns the rates of a step, given that the groups hold those of the step before.
     * @param epoch the step number.
     * @param initial whether the scheduler is being created.
     * @return the learning rate of each group.
     */
    protected abstract double[] rates(long epoch, boolean initial);

    /**
     * Returns the rates of a step computed from the initial rates alone, used when {@link SequentialLR} switches to
     * this scheduler.
     * @param epoch the step number.
     * @return the learning rate of each group.
     */
    protected double[] closedForm(long epoch) {
        return rates(epoch, false);
    }

    /**
     * Updates internal counters before the rates of a step are computed.
     * @param epoch the step number.
     */
    protected void advance(long epoch) {
    }

    /** Applies step 0. */
    protected final void start() {
        lastEpoch = -1;
        advanceAndApply(true);
    }

    private void advanceAndApply(boolean initial) {
        lastEpoch++;
        advance(lastEpoch);
        apply(rates(lastEpoch, initial));
    }

    /** Moves to the next step. */
    public void step() {
        advanceAndApply(false);
    }

    /**
     * Moves to the next step, given the metric that {@link ReduceLROnPlateau} watches. Other schedules ignore it.
     * @param metric the metric.
     */
    public void step(double metric) {
        step();
    }

    /** Starts over at step 0 from the initial rates. */
    final void restart() {
        lastEpoch = 0;
        apply(closedForm(0));
    }

    /** Forgets step 0, so that {@link #start} repeats it. */
    void rewind() {
        lastEpoch--;
    }

    /** Sets the learning rates of the groups. */
    final void apply(double[] rates) {
        var groups = optimizer.paramGroups();
        for (int i = 0; i < groups.size(); i++) groups.get(i).set("lr", rates[i]);
        lastLrs = rates.clone();
    }

    /** Records the rates that the groups hold now. */
    final void record() {
        lastLrs = optimizer.learningRates();
    }

    /**
     * Returns the rates that the groups hold.
     * @return the learning rate of each group.
     */
    protected final double[] current() {
        return optimizer.learningRates();
    }

    /**
     * Returns the initial rates scaled by a factor.
     * @param factor the factor.
     * @return the rates.
     */
    protected final double[] base(double factor) {
        return Arrays.stream(baseLrs).map(lr -> lr * factor).toArray();
    }

    /**
     * Returns the current rates scaled by a factor.
     * @param factor the factor.
     * @return the rates.
     */
    protected final double[] scaled(double factor) {
        return Arrays.stream(current()).map(lr -> lr * factor).toArray();
    }

    /**
     * Returns the optimizer whose rates this scheduler sets.
     * @return the optimizer.
     */
    public Optimizer optimizer() {
        return optimizer;
    }

    /**
     * Returns the rates set last.
     * @return the learning rate of each group.
     */
    public double[] lastLrs() {
        return lastLrs.clone();
    }

    /**
     * Returns how often to step this scheduler.
     * @return the step unit.
     */
    public StepUnit unit() {
        return unit;
    }

    /**
     * Changes how often to step this scheduler.
     * @param unit the step unit.
     */
    public void setUnit(StepUnit unit) {
        this.unit = unit;
    }

    /**
     * Returns the position of the schedule. The options it was created with are not included.
     * @return the state.
     */
    public Map<String, String> state() {
        Map<String, String> state = new LinkedHashMap<>();
        state.put("scheduler", getClass().getSimpleName());
        state.put("last_epoch", Long.toString(lastEpoch));
        state.put("base_lrs", join(baseLrs));
        state.put("last_lrs", join(lastLrs));
        save(state);
        return state;
    }

    /**
     * Restores a state returned by {@link #state} of a scheduler created with the same options.
     * @param state the state.
     * @throws IllegalArgumentException if it is the state of a different scheduler or number of groups.
     */
    public void loadState(Map<String, String> state) {
        if (!getClass().getSimpleName().equals(state.get("scheduler"))) {
            throw new IllegalArgumentException("State of " + state.get("scheduler") + " cannot be loaded into "
                    + getClass().getSimpleName());
        }
        double[] base = split(state.get("base_lrs"));
        if (base.length != baseLrs.length) throw new IllegalArgumentException("Different number of groups");
        lastEpoch = Long.parseLong(state.get("last_epoch"));
        baseLrs = base;
        load(state);
        apply(split(state.get("last_lrs")));
    }

    /**
     * Adds the fields of a subclass to the state.
     * @param state the state.
     */
    protected void save(Map<String, String> state) {
    }

    /**
     * Restores the fields of a subclass.
     * @param state the state.
     */
    protected void load(Map<String, String> state) {
    }

    private static String join(double[] values) {
        return Arrays.stream(values).mapToObj(Double::toString).collect(Collectors.joining(","));
    }

    private static double[] split(String values) {
        return Arrays.stream(values.split(",")).mapToDouble(Double::parseDouble).toArray();
    }

    /** One value for all groups, or one per group. */
    static double[] perGroup(Optimizer optimizer, double[] values, String name) {
        int n = optimizer.paramGroups().size();
        if (values.length == n) return values.clone();
        if (values.length != 1) throw new IllegalArgumentException(name + " needs 1 or " + n + " values");
        double[] result = new double[n];
        Arrays.fill(result, values[0]);
        return result;
    }

    /**
     * Returns a scheduler that sets the learning rate of every group to a function of the step number: the rate
     * after the n-th step is {@code rate.apply(n)}, and creating
     * it changes nothing. To scale the initial rates instead, use {@link LambdaLR}.
     *
     * @param optimizer the optimizer to schedule.
     * @param rate the learning rate as a function of the step number.
     * @return the scheduler.
     */
    public static LRScheduler schedule(Optimizer optimizer, TimeFunction rate) {
        var scheduler = new Schedule(optimizer, rate);
        scheduler.start();
        return scheduler;
    }

    private static final class Schedule extends LRScheduler {
        private final TimeFunction rate;

        Schedule(Optimizer optimizer, TimeFunction rate) {
            super(optimizer, StepUnit.BATCH);
            this.rate = rate;
        }

        @Override
        protected double[] rates(long epoch, boolean initial) {
            if (initial) return current();
            double[] rates = current();
            Arrays.fill(rates, rate.apply(Math.toIntExact(epoch)));
            return rates;
        }
    }

    /**
     * Returns a linear warm-up followed by cosine annealing: a {@link SequentialLR} of {@link LinearLR} and
     * {@link CosineAnnealingLR}. Step t of the warm-up has (t + 1) / (warmupSteps + 1) of the initial rate.
     *
     * @param optimizer the optimizer to schedule.
     * @param warmupSteps the number of warm-up steps.
     * @param totalSteps the number of steps in all.
     * @param minLrRatio the final rate as a fraction of the initial rate.
     * @return the scheduler.
     */
    public static LRScheduler warmupCosine(Optimizer optimizer, int warmupSteps, int totalSteps, double minLrRatio) {
        if (warmupSteps <= 0 || totalSteps <= warmupSteps) {
            throw new IllegalArgumentException("Need 0 < warmupSteps < totalSteps");
        }
        if (!(minLrRatio >= 0 && minLrRatio <= 1)) throw new IllegalArgumentException("Invalid ratio: " + minLrRatio);
        var warmup = new LinearLR(optimizer, 1.0 / (warmupSteps + 1), 1.0, warmupSteps);
        var cosine = CosineAnnealingLR.toRatio(optimizer, totalSteps - warmupSteps, minLrRatio);
        var scheduler = new SequentialLR(optimizer, java.util.List.of(warmup, cosine), warmupSteps);
        scheduler.setUnit(StepUnit.BATCH);
        return scheduler;
    }
}
