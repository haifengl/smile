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
package smile.deep;

import smile.deep.data.Batch;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

/**
 * A mini-batch dataset consists of data and an associated target (label).
 *
 * @param data The data samples.
 * @param target The sample labels.
 *
 * @author Haifeng Li
 */
public record SampleBatch(Tensor data, Tensor target) implements Batch {
    @Override
    public SampleBatch to(Device device) {
        Tensor x = data.to(device);
        try {
            return new SampleBatch(x, target.to(device));
        } catch (RuntimeException ex) {
            x.close();
            throw ex;
        }
    }

    @Override
    public void close() {
        data.close();
        target.close();
    }
}
