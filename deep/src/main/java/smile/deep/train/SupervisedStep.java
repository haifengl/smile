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

import smile.deep.Loss;
import smile.deep.SampleBatch;
import smile.deep.data.Batch;
import smile.deep.metric.Metric;
import smile.util.AutoScope;
import smile.deep.tensor.Tensor;

/** The loss of the model output against the target of a {@link SampleBatch}. */
record SupervisedStep<B extends Batch>(Loss criterion) implements TrainStep<B> {
    private static SampleBatch sample(Batch batch) {
        if (batch instanceof SampleBatch sample) return sample;
        throw new IllegalStateException("A loss function needs SampleBatch: give the trainer a TrainStep");
    }

    @Override
    public Tensor loss(TrainContext context, B batch) {
        SampleBatch sample = sample(batch);
        return criterion.apply(context.model().apply(sample.data()), sample.target());
    }

    @Override
    public Tensor evaluate(TrainContext context, B batch, Metric[] metrics) {
        SampleBatch sample = sample(batch);
        Tensor output;
        Tensor loss;
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            output = context.model().apply(sample.data());
            loss = criterion.apply(output, sample.target());
            output.detachFromScopes();
            loss.detachFromScopes();
        } finally {
            Tensor.pop();
        }

        // Outside the scope, as metrics keep tensors across batches.
        try (output) {
            for (Metric metric : metrics) {
                metric.update(output, sample.target());
            }
        }
        return loss;
    }
}
