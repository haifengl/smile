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
package smile.deep.data;

import java.util.function.UnaryOperator;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

/**
 * A batch of sequences padded to the length of the longest one.
 *
 * @param data the sequences, of shape [batch, length, ...].
 * @param lengths the length of each sequence before padding, on the CPU as
 *                packed RNN sequences need it.
 * @param target the targets, stacked.
 *
 * @author Haifeng Li
 */
public record PaddedBatch(Tensor data, Tensor lengths, Tensor target) implements Batch {
    @Override
    public PaddedBatch to(Device device) {
        return to(device, false);
    }

    @Override
    public PaddedBatch to(Device device, boolean nonBlocking) {
        return copy(t -> t.to(device, nonBlocking), t -> t.to(Device.CPU()));
    }

    @Override
    public PaddedBatch pin() {
        return copy(Tensor::pin, t -> t.to(Device.CPU()));
    }

    @Override
    public java.util.List<Tensor> tensors() {
        return java.util.List.of(data, lengths, target);
    }

    private PaddedBatch copy(UnaryOperator<Tensor> operator, UnaryOperator<Tensor> host) {
        Tensor x = operator.apply(data);
        Tensor n = null;
        try {
            n = host.apply(lengths);
            return new PaddedBatch(x, n, operator.apply(target));
        } catch (RuntimeException ex) {
            x.close();
            if (n != null) n.close();
            throw ex;
        }
    }

    @Override
    public void close() {
        data.close();
        lengths.close();
        target.close();
    }
}
