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
package smile.deep.amp;

import java.lang.foreign.MemorySegment;
import smile.deep.tensor.DeviceType;
import smile.deep.tensor.ScalarType;
import smile.torch.AutocastOps;

/**
 * Runs the operators created in a try-with-resources block in a lower precision where that
 * is safe (matrix products and convolutions), and in FP32 where it isn't (sums, losses),
 * as {@code torch.autocast} does. Use it around the forward pass and the loss, not around
 * the backward pass.
 *
 * <pre>{@code
 * try (var autocast = Autocast.enable(DeviceType.CUDA, ScalarType.BFloat16)) {
 *     loss = Loss.crossEntropy(model.apply(x), y);
 * }
 * loss.backward();
 * }</pre>
 *
 * <p>The state belongs to the thread, so close on the thread that enabled it, which can't
 * be a virtual thread. Regions nest. Operators that work without autograd are cast too.
 *
 * @author Haifeng Li
 */
public final class Autocast implements AutoCloseable {
    private final Thread thread = Thread.currentThread();
    private MemorySegment handle;

    private Autocast(MemorySegment handle) {
        this.handle = handle;
    }

    /**
     * Enables autocast with the cast cache on.
     * @param type the device type.
     * @param dtype {@code Half} or {@code BFloat16}.
     * @return the region, which closing ends.
     */
    public static Autocast enable(DeviceType type, ScalarType dtype) {
        return enable(type, dtype, true);
    }

    /**
     * Enables autocast.
     * @param type the device type.
     * @param dtype {@code Half} or {@code BFloat16}.
     * @param cacheEnabled whether to keep the cast weights until the outermost region ends.
     * @return the region, which closing ends.
     */
    public static Autocast enable(DeviceType type, ScalarType dtype, boolean cacheEnabled) {
        if (Thread.currentThread().isVirtual()) {
            throw new IllegalStateException("Autocast is thread-local and needs a platform thread");
        }
        MemorySegment handle = AutocastOps.enter(type.code(), dtype.code(), cacheEnabled);
        return new Autocast(handle);
    }

    /**
     * Returns whether autocast is on for a device type on this thread.
     * @param type the device type.
     * @return true if it is on.
     */
    public static boolean isEnabled(DeviceType type) {
        return AutocastOps.dtype(type.code()) >= 0;
    }

    @Override
    public void close() {
        if (handle == null) return;
        if (Thread.currentThread() != thread) {
            throw new IllegalStateException("Autocast is closed on another thread");
        }
        AutocastOps.exit(handle);
        handle = null;
    }
}
