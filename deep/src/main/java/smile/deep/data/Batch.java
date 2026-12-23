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

import java.util.List;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

/**
 * A mini-batch of samples. A batch owns its tensors and releases them on
 * {@link #close()}.
 *
 * @author Haifeng Li
 */
public interface Batch extends AutoCloseable {
    /**
     * Returns a copy of this batch on the given device. This batch is not
     * changed, and the caller closes both.
     *
     * @param device the compute device.
     * @return the batch on the device.
     */
    Batch to(Device device);

    /**
     * Like {@link #to(Device)}, but the copy may be asynchronous if this batch
     * is in pinned memory.
     *
     * @param device the compute device.
     * @param nonBlocking whether the copy may be asynchronous.
     * @return the batch on the device.
     */
    default Batch to(Device device, boolean nonBlocking) {
        return to(device);
    }

    /**
     * Returns a copy of this batch in pinned (page-locked) host memory, or this
     * batch itself if it doesn't support pinning, which is the default.
     *
     * @return the pinned batch.
     */
    default Batch pin() {
        return this;
    }

    /**
     * Returns the tensors of this batch. A {@link DataLoader} with a
     * {@link DataLoader.Builder#device device} needs them all, to keep their memory
     * until the computation that uses them is done.
     *
     * @return the tensors, or an empty list if the batch type doesn't report them.
     */
    default List<Tensor> tensors() {
        return List.of();
    }

    @Override
    void close();
}
