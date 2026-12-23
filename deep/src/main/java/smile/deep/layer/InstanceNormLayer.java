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

/**
 * Normalizes every channel of every sample on its own, for inputs with any number of
 * spatial dimensions.
 *
 * @author Haifeng Li
 */
public class InstanceNormLayer extends LayerBlock {
    private final double eps;
    private final double momentum;
    private final Tensor weight;
    private final Tensor bias;
    private final Tensor runningMean;
    private final Tensor runningVar;

    /**
     * Constructor without weights or running statistics.
     * @param channels the number of channels.
     */
    public InstanceNormLayer(int channels) {
        this(channels, 1E-5, 0.1, false, false);
    }

    /**
     * Constructor.
     * @param channels the number of channels.
     * @param eps added to the variance.
     * @param momentum the weight of a batch in the running statistics.
     * @param affine whether to learn a scale and a shift.
     * @param trackRunningStats whether to keep running statistics and use them in evaluation.
     */
    public InstanceNormLayer(int channels, double eps, double momentum, boolean affine, boolean trackRunningStats) {
        super("InstanceNorm");
        this.eps = eps;
        this.momentum = momentum;
        this.weight = affine ? addParameter("weight", Tensor.ones(channels)) : null;
        this.bias = affine ? addParameter("bias", Tensor.zeros(channels)) : null;
        this.runningMean = trackRunningStats ? addBuffer("running_mean", Tensor.zeros(channels)) : null;
        this.runningVar = trackRunningStats ? addBuffer("running_var", Tensor.ones(channels)) : null;
        if (trackRunningStats) {
            // Unused, but part of PyTorch's state_dict.
            addBuffer("num_batches_tracked",
                    Tensor.zeros(new Tensor.Options().dtype(smile.deep.tensor.ScalarType.Int64), 1).view(new long[0]));
        }
    }

    @Override
    public Tensor forward(Tensor input) {
        return Functional.instanceNorm(input, weight, bias, runningMean, runningVar,
                isTraining() || runningMean == null, momentum, eps);
    }
}
