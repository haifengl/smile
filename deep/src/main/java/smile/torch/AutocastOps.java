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
package smile.torch;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * The native autocast functions. Use {@code smile.deep.amp.Autocast}. They are bound by
 * symbol lookup, so a {@code smile_torch} build without them fails with
 * {@link UnsupportedOperationException}.
 *
 * @author Haifeng Li
 */
public final class AutocastOps {
    private AutocastOps() {
    }

    private static final class B {
        static final MethodHandle ENTER = h("smile_autocast_enter",
                FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT));
        static final MethodHandle EXIT = h("smile_autocast_exit", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle DTYPE = h("smile_autocast_dtype", FunctionDescriptor.of(JAVA_INT, JAVA_INT));

        private static MethodHandle h(String name, FunctionDescriptor descriptor) {
            return smile_torch_h.SYMBOL_LOOKUP.find(name)
                    .map(symbol -> Linker.nativeLinker().downcallHandle(symbol, descriptor))
                    .orElseThrow(() -> new UnsupportedOperationException(
                            name + " is not available in this build of smile_torch"));
        }
    }

    /**
     * Enables autocast.
     * @param deviceType the {@code ST_DeviceType} code.
     * @param dtype the scalar type code.
     * @param cacheEnabled whether to cache cast weights.
     * @return the handle for {@link #exit}.
     * @throws IllegalArgumentException if the device or dtype is not supported.
     */
    public static MemorySegment enter(int deviceType, int dtype, boolean cacheEnabled) {
        MemorySegment handle;
        try {
            handle = (MemorySegment) B.ENTER.invokeExact(deviceType, dtype, cacheEnabled ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_autocast_enter", t);
        }
        if (handle.equals(MemorySegment.NULL)) {
            MemorySegment error = smile_torch_h.smile_last_error();
            throw new IllegalArgumentException(error.reinterpret(Long.MAX_VALUE).getString(0));
        }
        return handle;
    }

    /**
     * Restores the state before {@link #enter}.
     * @param handle the handle, which is freed.
     */
    public static void exit(MemorySegment handle) {
        try {
            B.EXIT.invokeExact(handle);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_autocast_exit", t);
        }
    }

    /**
     * Returns the autocast dtype of this thread.
     * @param deviceType the {@code ST_DeviceType} code.
     * @return the scalar type code, or -1 if autocast is off.
     */
    public static int dtype(int deviceType) {
        try {
            return (int) B.DTYPE.invokeExact(deviceType);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_autocast_dtype", t);
        }
    }
}
