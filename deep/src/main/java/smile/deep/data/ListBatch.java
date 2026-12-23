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

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

/**
 * A batch whose targets have different shapes, such as the boxes of each image
 * in object detection.
 *
 * @param data the data, stacked.
 * @param targets the target of each sample.
 *
 * @author Haifeng Li
 */
public record ListBatch(Tensor data, List<Tensor> targets) implements Batch {
    @Override
    public ListBatch to(Device device) {
        return to(device, false);
    }

    @Override
    public ListBatch to(Device device, boolean nonBlocking) {
        return copy(t -> t.to(device, nonBlocking));
    }

    @Override
    public ListBatch pin() {
        return copy(Tensor::pin);
    }

    @Override
    public List<Tensor> tensors() {
        List<Tensor> all = new ArrayList<>(targets.size() + 1);
        all.add(data);
        all.addAll(targets);
        return all;
    }

    private ListBatch copy(UnaryOperator<Tensor> operator) {
        Tensor x = operator.apply(data);
        List<Tensor> y = new ArrayList<>(targets.size());
        try {
            for (Tensor target : targets) {
                y.add(operator.apply(target));
            }
            return new ListBatch(x, y);
        } catch (RuntimeException ex) {
            x.close();
            y.forEach(Tensor::close);
            throw ex;
        }
    }

    @Override
    public void close() {
        data.close();
        targets.forEach(Tensor::close);
    }
}
