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
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * The native side of streams and events. Use {@code smile.deep.CudaStream} and {@code CudaEvent}.
 * The functions are bound by symbol lookup, so a {@code smile_torch} build without them
 * fails with {@link UnsupportedOperationException}.
 *
 * @author Haifeng Li
 */
public final class StreamOps {
    private StreamOps() {
    }

    private static final class B {
        static final MethodHandle STREAM_NEW = h("smile_stream_new", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_BYTE));
        static final MethodHandle STREAM_CURRENT = h("smile_stream_current", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_BYTE));
        static final MethodHandle EXCHANGE = h("smile_stream_exchange", FunctionDescriptor.of(ADDRESS, ADDRESS));
        static final MethodHandle STREAM_SYNCHRONIZE = h("smile_stream_synchronize", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle STREAM_QUERY = h("smile_stream_query", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        static final MethodHandle STREAM_FREE = h("smile_stream_free", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle EVENT_NEW = h("smile_event_new", FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_INT));
        static final MethodHandle RECORD = h("smile_event_record", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        static final MethodHandle BLOCK = h("smile_event_block", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        static final MethodHandle EVENT_SYNCHRONIZE = h("smile_event_synchronize", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle EVENT_QUERY = h("smile_event_query", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        static final MethodHandle ELAPSED = h("smile_event_elapsed_ms", FunctionDescriptor.of(JAVA_DOUBLE, ADDRESS, ADDRESS));
        static final MethodHandle EVENT_FREE = h("smile_event_free", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle RECORD_STREAM = h("smile_tensor_record_stream", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));

        private static MethodHandle h(String name, FunctionDescriptor descriptor) {
            return smile_torch_h.SYMBOL_LOOKUP.find(name)
                    .map(symbol -> Linker.nativeLinker().downcallHandle(symbol, descriptor))
                    .orElseThrow(() -> new UnsupportedOperationException(
                            name + " is not available in this build of smile_torch"));
        }
    }

    /** A call that may throw, checked for the native error afterwards. */
    private interface Call<T> {
        T run() throws Throwable;
    }

    private static <T> T call(Call<T> call) {
        T result;
        try {
            result = call.run();
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(t);
        }
        String error = Native.lastError();
        if (!error.isEmpty()) {
            throw new IllegalStateException(error);
        }
        return result;
    }

    /** Returns a stream of the pool. @param type the device type. @param index the device. @return the handle. */
    public static MemorySegment newStream(int type, byte index) {
        return call(() -> (MemorySegment) B.STREAM_NEW.invokeExact(type, index));
    }

    /** Returns the current stream. @param type the device type. @param index the device. @return the handle. */
    public static MemorySegment currentStream(int type, byte index) {
        return call(() -> (MemorySegment) B.STREAM_CURRENT.invokeExact(type, index));
    }

    /** Makes a stream current. @param stream the stream. @return the previous stream. */
    public static MemorySegment exchange(MemorySegment stream) {
        return call(() -> (MemorySegment) B.EXCHANGE.invokeExact(stream));
    }

    /** Waits for a stream. @param stream the stream. */
    public static void synchronizeStream(MemorySegment stream) {
        call(() -> {
            B.STREAM_SYNCHRONIZE.invokeExact(stream);
            return null;
        });
    }

    /** Returns whether a stream is done. @param stream the stream. @return true if it is. */
    public static boolean queryStream(MemorySegment stream) {
        return call(() -> (int) B.STREAM_QUERY.invokeExact(stream)) != 0;
    }

    /** Frees a stream handle. @param stream the handle. */
    public static void freeStream(MemorySegment stream) {
        call(() -> {
            B.STREAM_FREE.invokeExact(stream);
            return null;
        });
    }

    /** Returns a new event. @param type the device type. @param timing whether it keeps its time. @return the handle. */
    public static MemorySegment newEvent(int type, boolean timing) {
        return call(() -> (MemorySegment) B.EVENT_NEW.invokeExact(type, timing ? 1 : 0));
    }

    /** Records an event. @param event the event. @param stream the stream. */
    public static void record(MemorySegment event, MemorySegment stream) {
        call(() -> {
            B.RECORD.invokeExact(event, stream);
            return null;
        });
    }

    /** Makes a stream wait for an event. @param event the event. @param stream the stream. */
    public static void block(MemorySegment event, MemorySegment stream) {
        call(() -> {
            B.BLOCK.invokeExact(event, stream);
            return null;
        });
    }

    /** Waits for an event. @param event the event. */
    public static void synchronizeEvent(MemorySegment event) {
        call(() -> {
            B.EVENT_SYNCHRONIZE.invokeExact(event);
            return null;
        });
    }

    /** Returns whether an event happened. @param event the event. @return true if it did. */
    public static boolean queryEvent(MemorySegment event) {
        return call(() -> (int) B.EVENT_QUERY.invokeExact(event)) != 0;
    }

    /** Returns the time between events. @param start the first. @param end the second. @return milliseconds. */
    public static double elapsedMillis(MemorySegment start, MemorySegment end) {
        return call(() -> (double) B.ELAPSED.invokeExact(start, end));
    }

    /** Frees an event handle. @param event the handle. */
    public static void freeEvent(MemorySegment event) {
        call(() -> {
            B.EVENT_FREE.invokeExact(event);
            return null;
        });
    }

    /** Records the use of a tensor by a stream. @param tensor the tensor. @param stream the stream. */
    public static void recordStream(MemorySegment tensor, MemorySegment stream) {
        call(() -> {
            B.RECORD_STREAM.invokeExact(tensor, stream);
            return null;
        });
    }
}
