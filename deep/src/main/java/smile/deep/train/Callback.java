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
package smile.deep.train;

import java.util.Map;
import smile.deep.tensor.Tensor;

/**
 * Observes, and may stop, a training run.
 *
 * @author Haifeng Li
 */
public interface Callback {
    /**
     * Called before the first batch.
     * @param context the training context.
     */
    default void onFitStart(TrainContext context) { }

    /**
     * Called before an epoch, also when training resumes in the middle of it.
     * @param context the training context.
     */
    default void onEpochStart(TrainContext context) { }

    /**
     * Called after the last batch of an epoch, before its evaluation.
     * @param context the training context.
     */
    default void onEpochEnd(TrainContext context) { }

    /**
     * Called after the backward pass of each mini-batch. Reading the loss here
     * synchronizes with the device, so prefer {@link #onLog}.
     *
     * @param context the training context.
     * @param loss the loss on the device of the model.
     */
    default void onBatchEnd(TrainContext context, Tensor loss) { }

    /**
     * Called every {@code logEvery} optimizer steps.
     *
     * @param context the training context.
     * @param loss the mean loss of the mini-batches since the last call.
     */
    default void onLog(TrainContext context, double loss) { }

    /**
     * Called after an evaluation on the validation data, while the model holds
     * the weights that were evaluated (the average, with EMA).
     *
     * @param context the training context.
     * @param results the metrics by name, and the "loss".
     */
    default void onEvalEnd(TrainContext context, Map<String, Double> results) { }

    /**
     * Called when training ends normally.
     * @param context the training context.
     * @param result the result.
     */
    default void onFitEnd(TrainContext context, FitResult result) { }

    /**
     * Called when training fails, before the exception is rethrown.
     * @param context the training context.
     * @param exception the exception.
     */
    default void onException(TrainContext context, RuntimeException exception) { }

    /**
     * Returns whether to stop training after the current step.
     * @return true to stop.
     */
    default boolean requestStop() {
        return false;
    }

    /**
     * Returns the state to save in a checkpoint.
     * @return the state.
     */
    default Map<String, String> state() {
        return Map.of();
    }

    /**
     * Restores the state of a checkpoint.
     * @param state the state returned by {@link #state}.
     */
    default void loadState(Map<String, String> state) { }
}
