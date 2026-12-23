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

import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import java.util.ArrayList;
import java.util.List;

/**
 * A multi-layer Elman recurrent network, h_t = f(W_ih x_t + b_ih + W_hh h_{t-1} + b_hh)
 * with f either tanh or ReLU. Weight names are those of PyTorch.
 *
 * @author Haifeng Li
 */
public class RNNLayer extends LayerBlock {
    private final int layers;
    private final int hidden;
    private final boolean relu;
    private final boolean bias;
    private final boolean batchFirst;
    private final boolean bidirectional;
    private final double dropout;
    private final Tensor[] parameters;

    /**
     * A one-layer tanh network.
     * @param input the input size.
     * @param hidden the hidden size.
     */
    public RNNLayer(int input, int hidden) {
        this(input, hidden, 1, false, true, false, 0, false);
    }

    /**
     * Constructor.
     * @param input the input size.
     * @param hidden the hidden size.
     * @param layers the number of stacked layers.
     * @param relu whether to use ReLU instead of tanh.
     * @param bias whether to add bias terms.
     * @param batchFirst whether the input is [batch, time, feature] instead of [time, batch, feature].
     * @param dropout the dropout probability between layers.
     * @param bidirectional whether to also run backward in time.
     */
    public RNNLayer(int input, int hidden, int layers, boolean relu, boolean bias, boolean batchFirst,
                    double dropout, boolean bidirectional) {
        super("RNN");
        this.layers = layers;
        this.hidden = hidden;
        this.relu = relu;
        this.bias = bias;
        this.batchFirst = batchFirst;
        this.dropout = dropout;
        this.bidirectional = bidirectional;
        int directions = bidirectional ? 2 : 1;
        double bound = 1 / Math.sqrt(hidden);
        List<Tensor> list = new ArrayList<>();
        for (int layer = 0; layer < layers; layer++) {
            long in = layer == 0 ? input : (long) hidden * directions;
            for (int direction = 0; direction < directions; direction++) {
                String suffix = "_l" + layer + (direction == 1 ? "_reverse" : "");
                list.add(addParameter("weight_ih" + suffix, uniform(bound, hidden, in)));
                list.add(addParameter("weight_hh" + suffix, uniform(bound, hidden, hidden)));
                if (bias) {
                    list.add(addParameter("bias_ih" + suffix, uniform(bound, hidden)));
                    list.add(addParameter("bias_hh" + suffix, uniform(bound, hidden)));
                }
            }
        }
        this.parameters = list.toArray(Tensor[]::new);
    }

    private static Tensor uniform(double bound, long... shape) {
        return Tensor.rand(shape).mul_(2 * bound).sub_(bound);
    }

    /**
     * The result of a forward pass.
     * @param output the hidden states of the last layer at every time step.
     * @param hidden the final hidden state of every layer and direction.
     */
    public record Output(Tensor output, Tensor hidden) {
    }

    /**
     * Forward pass.
     * @param input the sequences.
     * @param h0 the initial [layers * directions, batch, hidden] state, or null for zeros.
     * @return the outputs and final states.
     */
    public Output forward(Tensor input, Tensor h0) {
        Tensor state = h0;
        if (state == null) {
            long batch = input.shape()[batchFirst ? 0 : 1];
            var options = new Tensor.Options().device(input.device()).dtype(input.dtype());
            state = Tensor.zeros(options, layers * (bidirectional ? 2L : 1L), batch, hidden);
        }
        Tensor[] out = Aten.callGrad(relu ? AtenOps.RNN_RELU_INPUT : AtenOps.RNN_TANH_INPUT,
                input, state, parameters, bias, layers, dropout, isTraining(), bidirectional, batchFirst);
        return new Output(out[0], out[1]);
    }

    @Override
    public Tensor forward(Tensor input) {
        return forward(input, null).output();
    }
}
