/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep;

import java.lang.foreign.MemorySegment;
import smile.deep.tensor.Device;
import smile.torch.StreamOps;

/**
 * A queue of CUDA work, as {@code torch.cuda.Stream}. Work on one stream runs in order; work on
 * different streams may run at the same time, such as a copy and a computation. A tensor made on
 * one stream and used on another needs the second to {@link #waitFor wait} for the first, and
 * {@link smile.deep.tensor.Tensor#recordStream recordStream}.
 *
 * <p>Streams come from a pool of LibTorch, so several objects may share one. Which stream is
 * current belongs to the thread.
 *
 * @author Haifeng Li
 */
public final class CudaStream implements AutoCloseable {
    private final Device device;
    private MemorySegment handle;

    /**
     * Takes a stream of a device from the pool.
     * @param device a CUDA device.
     */
    public CudaStream(Device device) {
        this(device, StreamOps.newStream(check(device).type().code(), device.index()));
    }

    private CudaStream(Device device, MemorySegment handle) {
        this.device = device;
        this.handle = handle;
    }

    private static Device check(Device device) {
        if (!device.isCUDA()) {
            throw new IllegalArgumentException("Not a CUDA device: " + device);
        }
        return device;
    }

    /**
     * Returns the stream that this thread submits the work of a device to.
     * @param device a CUDA device.
     * @return the stream.
     */
    public static CudaStream current(Device device) {
        return new CudaStream(device, StreamOps.currentStream(check(device).type().code(), device.index()));
    }

    /**
     * Returns the device of the stream.
     * @return the device.
     */
    public Device device() {
        return device;
    }

    /**
     * Makes this the current stream of its device on this thread.
     * <pre>{@code
     * try (var guard = stream.use()) {
     *     y = x.to(device, true);
     * }
     * }</pre>
     * @return the guard, which closing restores the previous stream.
     */
    public Guard use() {
        return new Guard(StreamOps.exchange(handle()));
    }

    /**
     * Makes the later work of this stream wait for an event, without blocking the caller.
     * @param event the event.
     */
    public void waitFor(CudaEvent event) {
        StreamOps.block(event.handle(), handle());
    }

    /** Blocks until all work of this stream is done. */
    public void synchronize() {
        StreamOps.synchronizeStream(handle());
    }

    /**
     * Returns whether all work of this stream is done.
     * @return true if it is.
     */
    public boolean query() {
        return StreamOps.queryStream(handle());
    }

    /**
     * Records the use of a tensor; see {@code Tensor.recordStream}.
     * @param tensor the tensor handle.
     */
    public void record(MemorySegment tensor) {
        StreamOps.recordStream(tensor, handle());
    }

    MemorySegment handle() {
        if (handle == null) {
            throw new IllegalStateException("The stream is closed");
        }
        return handle;
    }

    @Override
    public void close() {
        if (handle == null) return;
        StreamOps.freeStream(handle);
        handle = null;
    }

    /** Restores the previous stream. */
    public static final class Guard implements AutoCloseable {
        private final Thread thread = Thread.currentThread();
        private MemorySegment previous;

        private Guard(MemorySegment previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (previous == null) return;
            if (Thread.currentThread() != thread) {
                throw new IllegalStateException("The stream is restored on another thread");
            }
            StreamOps.freeStream(StreamOps.exchange(previous));
            StreamOps.freeStream(previous);
            previous = null;
        }
    }
}
