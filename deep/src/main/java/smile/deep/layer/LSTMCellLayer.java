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

/**
 * One step of an LSTM. Weight names are those of PyTorch.
 *
 * @author Haifeng Li
 */
public class LSTMCellLayer extends LayerBlock {
    private final int hidden;
    private final Tensor weightIh;
    private final Tensor weightHh;
    private final Tensor biasIh;
    private final Tensor biasHh;

    /**
     * Constructor.
     * @param input the input size.
     * @param hidden the hidden size.
     * @param bias whether to add bias terms.
     */
    public LSTMCellLayer(int input, int hidden, boolean bias) {
        super("LSTMCell");
        this.hidden = hidden;
        double bound = 1 / Math.sqrt(hidden);
        this.weightIh = addParameter("weight_ih", uniform(bound, 4L * hidden, input));
        this.weightHh = addParameter("weight_hh", uniform(bound, 4L * hidden, hidden));
        this.biasIh = bias ? addParameter("bias_ih", uniform(bound, 4L * hidden)) : null;
        this.biasHh = bias ? addParameter("bias_hh", uniform(bound, 4L * hidden)) : null;
    }

    private static Tensor uniform(double bound, long... shape) {
        return Tensor.rand(shape).mul_(2 * bound).sub_(bound);
    }

    /**
     * The state of an LSTM.
     * @param hidden the hidden state.
     * @param cell the cell state.
     */
    public record State(Tensor hidden, Tensor cell) {
    }

    /**
     * One step.
     * @param input the [batch, input] values.
     * @param previous the previous state, or null for zeros.
     * @return the next state.
     */
    public State forward(Tensor input, State previous) {
        Tensor[] hx;
        if (previous == null) {
            Tensor state;
            state = Tensor.zeros(new Tensor.Options().device(input.device()).dtype(input.dtype()),
                    input.shape()[0], hidden);
            hx = new Tensor[] {state, state};
        } else {
            hx = new Tensor[] {previous.hidden(), previous.cell()};
        }
        Tensor[] out = Aten.callGrad(AtenOps.LSTM_CELL, input, hx, weightIh, weightHh, biasIh, biasHh);
        return new State(out[0], out[1]);
    }

    /**
     * One step from a zero state.
     * @param input the [batch, input] values.
     * @return the next hidden state.
     */
    @Override
    public Tensor forward(Tensor input) {
        return forward(input, (State) null).hidden();
    }
}
