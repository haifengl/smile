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
package smile.deep.layer;

import smile.deep.Functional;
import smile.deep.tensor.Tensor;
import smile.deep.tensor.ScalarType;

/**
 * Batch normalization of a [batch, channel, depth, height, width] input.
 *
 * @author Haifeng Li
 */
public class BatchNorm3dLayer extends LayerBlock {
    private final double eps;
    private final double momentum;
    private final Tensor weight;
    private final Tensor bias;
    private final Tensor runningMean;
    private final Tensor runningVar;
    private final Tensor batches;

    /**
     * Constructor.
     * @param channels the number of channels.
     */
    public BatchNorm3dLayer(int channels) {
        this(channels, 1E-5, 0.1, true);
    }

    /**
     * Constructor.
     * @param channels the number of channels.
     * @param eps added to the variance.
     * @param momentum the weight of a batch in the running statistics.
     * @param affine whether to learn a scale and a shift.
     */
    public BatchNorm3dLayer(int channels, double eps, double momentum, boolean affine) {
        super("BatchNorm3d");
        this.eps = eps;
        this.momentum = momentum;
        this.weight = affine ? addParameter("weight", Tensor.ones(channels)) : null;
        this.bias = affine ? addParameter("bias", Tensor.zeros(channels)) : null;
        this.runningMean = addBuffer("running_mean", Tensor.zeros(channels));
        this.runningVar = addBuffer("running_var", Tensor.ones(channels));
        this.batches = addBuffer("num_batches_tracked",
                Tensor.zeros(new Tensor.Options().dtype(ScalarType.Int64), 1).view(new long[0]));
    }

    @Override
    public Tensor forward(Tensor input) {
        if (isTraining()) batches.add_(1);
        return Functional.batchNorm(input, weight, bias, runningMean, runningVar, isTraining(), momentum, eps);
    }
}
