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

import smile.deep.metric.Metric;
import smile.util.AutoScope;
import smile.deep.tensor.Tensor;
import smile.deep.data.Batch;

/**
 * Computes the loss of a mini-batch. This is where a model that isn't
 * "forward, then loss of prediction and target" plugs into {@link Trainer}.
 * The batch is already on the device of the model.
 *
 * @param <B> the batch type.
 *
 * @author Haifeng Li
 */
@FunctionalInterface
public interface TrainStep<B extends Batch> {
    /**
     * Returns the loss of a batch in training. The tensors created here are
     * released after the backward pass, so detach from the scopes any that is
     * kept longer.
     *
     * @param context the training context.
     * @param batch the mini-batch.
     * @return the scalar loss.
     */
    Tensor loss(TrainContext context, B batch);

    /**
     * Evaluates a batch: updates the metrics and returns the loss. It is called
     * in evaluation mode without gradients. The default returns {@link #loss}
     * and doesn't support metrics.
     *
     * @param context the training context.
     * @param batch the mini-batch.
     * @param metrics the metrics to update.
     * @return the scalar loss, which the caller closes, or null for none.
     */
    default Tensor evaluate(TrainContext context, B batch, Metric[] metrics) {
        if (metrics.length > 0) {
            throw new UnsupportedOperationException("Override TrainStep.evaluate to update metrics");
        }
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor loss = loss(context, batch);
            loss.detachFromScopes();
            return loss;
        } finally {
            Tensor.pop();
        }
    }
}
