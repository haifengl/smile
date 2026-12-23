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
import smile.deep.tensor.DeviceType;
import smile.torch.StreamOps;

/**
 * A mark in the work of a stream, as {@code torch.cuda.Event}: another stream or the caller can
 * wait for it, and two marks of a timing event measure the time of the work between them.
 *
 * @author Haifeng Li
 */
public final class CudaEvent implements AutoCloseable {
    private MemorySegment handle;

    /**
     * Constructor of an event without timing.
     */
    public CudaEvent() {
        this(false);
    }

    /**
     * Constructor.
     * @param timing whether {@link #elapsedMillis} works with this event.
     */
    public CudaEvent(boolean timing) {
        this.handle = StreamOps.newEvent(DeviceType.CUDA.code(), timing);
    }

    /**
     * Marks the current end of the work of a stream, replacing an earlier mark.
     * @param stream the stream.
     * @return this event.
     */
    public CudaEvent record(CudaStream stream) {
        StreamOps.record(handle(), stream.handle());
        return this;
    }

    /** Blocks until the work before the mark is done. */
    public void synchronize() {
        StreamOps.synchronizeEvent(handle());
    }

    /**
     * Returns whether the work before the mark is done.
     * @return true if it is, or if the event was never recorded.
     */
    public boolean query() {
        return StreamOps.queryEvent(handle());
    }

    /**
     * Returns the time from this mark to another. Both must be timing events whose work is done.
     * @param end the later mark.
     * @return milliseconds, negative if {@code end} is earlier.
     */
    public double elapsedMillis(CudaEvent end) {
        return StreamOps.elapsedMillis(handle(), end.handle());
    }

    MemorySegment handle() {
        if (handle == null) {
            throw new IllegalStateException("The event is closed");
        }
        return handle;
    }

    @Override
    public void close() {
        if (handle == null) return;
        StreamOps.freeEvent(handle);
        handle = null;
    }
}
