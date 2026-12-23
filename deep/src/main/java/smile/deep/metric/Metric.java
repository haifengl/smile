/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.metric;

import java.util.Map;
import smile.deep.SampleBatch;
import smile.deep.data.Batch;
import smile.deep.tensor.Tensor;

/**
 * The class metrics keeps track of metric states, which enables them to
 * be able to calculate values through accumulations and synchronizations
 * across multiple processes.
 *
 * <p>A metric that reports several values returns them from {@link #results()}.
 *
 * @author Haifeng Li
 */
public interface Metric {
    /**
     * Returns the name of metric.
     * @return the name of metric.
     */
    String name();

    /**
     * Updates the metric states with input data. This is often used when
     * new data needs to be added for metric computation.
     *
     * @param output the model output.
     * @param target the ground truth.
     */
    void update(Tensor output, Tensor target);

    /**
     * Computes the metric value from the metric state, which are updated by
     * previous update() calls. The compute frequency can be less than the
     * update frequency.
     * @return the metric value.
     */
    double compute();

    /**
     * Resets the metric state variables to their default value. Usually
     * this is called at the end of every epoch to clean up metric states.
     */
    void reset();

    /**
     * Returns the values of this metric by name, which is how evaluation reports them. The
     * default is {@link #compute()} under {@link #name()}.
     * @return the values.
     */
    default Map<String, Double> results() {
        return Map.of(name(), compute());
    }

    /**
     * Updates the states with a batch of data. The default takes the target of a
     * {@link SampleBatch}; a metric of other batches overrides it.
     * @param batch the batch.
     * @param output the model output.
     */
    default void update(Batch batch, Tensor output) {
        if (batch instanceof SampleBatch sample) {
            update(output, sample.target());
        } else {
            throw new UnsupportedOperationException(name() + " doesn't support " + batch.getClass().getName());
        }
    }

    /**
     * Adds the states of another metric of the same kind and configuration, as if this metric
     * had also seen its data, to combine parts evaluated separately.
     * @param other the other metric, which isn't changed.
     * @return this metric.
     */
    default Metric merge(Metric other) {
        throw new UnsupportedOperationException(name() + " doesn't support merge");
    }

    /**
     * Returns whether a larger value of the metric is better, as early stopping
     * and checkpoint selection need to know.
     * @return true if larger is better.
     */
    default boolean higherIsBetter() {
        return true;
    }
}
