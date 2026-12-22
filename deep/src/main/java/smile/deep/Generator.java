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

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Cleaner;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.torch.Native;
import smile.torch.RngNative;

/**
 * A stream of random numbers on a device, the counterpart of {@code torch.Generator}. Sampling operators that accept
 * a generator draw from it and leave the global stream alone. A generator is not thread-safe as a source of
 * reproducible sequences: concurrent draws interleave.
 *
 * <p>Sequences are specific to the device type: the same seed gives different numbers on CPU and CUDA.
 *
 * @author Haifeng Li
 */
public final class Generator implements AutoCloseable {
    private final MemorySegment handle;
    private final Device device;
    private final Cleaner.Cleanable cleanable;

    private Generator(Device device, MemorySegment handle) {
        this.device = device;
        this.handle = handle;
        this.cleanable = Native.CLEANER.register(this, new Free(handle));
    }

    private record Free(MemorySegment handle) implements Runnable {
        @Override
        public void run() {
            try {
                RngNative.FREE.invokeExact(handle);
            } catch (Throwable t) {
                throw new IllegalStateException("smile_generator_free", t);
            }
        }
    }

    /**
     * Creates an independent generator.
     * @param device the device on which it generates.
     * @param seed the seed.
     * @return the generator.
     */
    public static Generator of(Device device, long seed) {
        RngNative.require();
        try {
            return wrap(device, (MemorySegment) RngNative.CREATE.invokeExact(
                    (int) device.type().value(), (int) device.index(), seed));
        } catch (Throwable t) {
            throw rethrow("smile_generator_create", t);
        }
    }

    /** The global generator of a device, for state capture. */
    static Generator global(Device device) {
        RngNative.require();
        try {
            return wrap(device, (MemorySegment) RngNative.DEFAULT.invokeExact(
                    (int) device.type().value(), (int) device.index()));
        } catch (Throwable t) {
            throw rethrow("smile_generator_default", t);
        }
    }

    private static Generator wrap(Device device, MemorySegment handle) {
        if (handle.equals(MemorySegment.NULL)) {
            throw new IllegalStateException(RngNative.lastError());
        }
        return new Generator(device, handle);
    }

    private static RuntimeException rethrow(String function, Throwable t) {
        return t instanceof RuntimeException e ? e : new IllegalStateException(function, t);
    }

    /**
     * Returns the device of the generator.
     * @return the device.
     */
    public Device device() {
        return device;
    }

    /**
     * Returns the native handle.
     * @return the native handle.
     */
    public MemorySegment handle() {
        return handle;
    }

    /**
     * Reseeds the generator.
     * @param seed the seed.
     * @return this generator.
     */
    public Generator manualSeed(long seed) {
        check(RngNative.MANUAL_SEED, "smile_generator_manual_seed", seed);
        return this;
    }

    private void check(MethodHandle method, String function, long seed) {
        try {
            if ((int) method.invokeExact(handle, seed) != 0) {
                throw new IllegalStateException(RngNative.lastError());
            }
        } catch (Throwable t) {
            throw rethrow(function, t);
        }
    }

    /**
     * Returns the seed the generator was last seeded with.
     * @return the seed.
     */
    public long initialSeed() {
        try {
            return (long) RngNative.INITIAL_SEED.invokeExact(handle);
        } catch (Throwable t) {
            throw rethrow("smile_generator_initial_seed", t);
        }
    }

    /**
     * Returns the state, from which {@link #setState} resumes the sequence.
     * @return the state.
     */
    public byte[] state() {
        try {
            MemorySegment state = (MemorySegment) RngNative.GET_STATE.invokeExact(handle);
            if (state.equals(MemorySegment.NULL)) {
                throw new IllegalStateException(RngNative.lastError());
            }
            try (Tensor t = new Tensor(state)) {
                return t.byteArray();
            }
        } catch (Throwable t) {
            throw rethrow("smile_generator_get_state", t);
        }
    }

    /**
     * Restores a state returned by {@link #state} of a generator of the same device type.
     * @param state the state.
     */
    public void setState(byte[] state) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment bytes = arena.allocateFrom(ValueLayout.JAVA_BYTE, state);
            if ((int) RngNative.SET_STATE.invokeExact(handle, bytes, (long) state.length) != 0) {
                throw new IllegalStateException(RngNative.lastError());
            }
        } catch (Throwable t) {
            throw rethrow("smile_generator_set_state", t);
        }
    }

    @Override
    public void close() {
        cleanable.clean();
    }
}
