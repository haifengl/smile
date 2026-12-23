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

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import smile.deep.tensor.Tensor;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * The native side of custom autograd functions. Use {@code smile.deep.AutogradFunction}.
 * The functions are bound by symbol lookup, so a {@code smile_torch} build without them
 * fails with {@link UnsupportedOperationException}.
 *
 * @author Haifeng Li
 */
public final class FunctionOps {
    private FunctionOps() {
    }

    /** The most tensors a function returns or saves. */
    private static final int MAX_TENSORS = 64;

    /** The Java side of the calls. Implementations may throw. */
    public interface Callbacks {
        /**
         * Computes the outputs of a call.
         * @param id the call.
         * @param inputs the inputs, which the callee closes.
         * @param frame the state of this callback.
         */
        void forward(long id, Tensor[] inputs, MemorySegment frame);

        /**
         * Computes the gradients of the inputs of a call.
         * @param id the call.
         * @param grads the gradients of the outputs, null where undefined, which the callee closes.
         * @param frame the state of this callback.
         */
        void backward(long id, Tensor[] grads, MemorySegment frame);

        /**
         * The graph of a call is gone.
         * @param id the call.
         */
        void release(long id);
    }

    private static final class B {
        static final MethodHandle APPLY = h("smile_autograd_function_apply", FunctionDescriptor.of(JAVA_INT,
                JAVA_LONG, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT));
        static final MethodHandle OUTPUTS = h("smile_function_frame_outputs",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG));
        static final MethodHandle SAVE = h("smile_function_frame_save",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG));
        static final MethodHandle NON_DIFFERENTIABLE = h("smile_function_frame_mark_non_differentiable",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_LONG));
        static final MethodHandle SAVED = h("smile_function_frame_saved",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
        static final MethodHandle NEEDS_INPUT_GRAD = h("smile_function_frame_needs_input_grad",
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG));
        static final MethodHandle FAIL = h("smile_function_frame_fail", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS));
        static final MethodHandle GRAD_MODE = h("smile_grad_mode_set", FunctionDescriptor.of(JAVA_INT, JAVA_INT));

        private static MethodHandle h(String name, FunctionDescriptor descriptor) {
            return smile_torch_h.SYMBOL_LOOKUP.find(name)
                    .map(symbol -> Linker.nativeLinker().downcallHandle(symbol, descriptor))
                    .orElseThrow(() -> new UnsupportedOperationException(
                            name + " is not available in this build of smile_torch"));
        }
    }

    /** The upcall stubs, which live as long as the JVM. */
    private static final class Stubs {
        static volatile Callbacks callbacks;
        static final MemorySegment FORWARD = call("forward");
        static final MemorySegment BACKWARD = call("backward");
        static final MemorySegment RELEASE = stub("release",
                MethodType.methodType(void.class, long.class), FunctionDescriptor.ofVoid(JAVA_LONG));

        private static MemorySegment call(String name) {
            return stub(name,
                    MethodType.methodType(int.class, long.class, MemorySegment.class, long.class, MemorySegment.class),
                    FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS));
        }

        private static MemorySegment stub(String name, MethodType type, FunctionDescriptor descriptor) {
            try {
                return Linker.nativeLinker().upcallStub(
                        MethodHandles.lookup().findStatic(Stubs.class, name, type), descriptor, Arena.global());
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        // An exception escaping an upcall ends the JVM: everything is caught.
        static int forward(long id, MemorySegment tensors, long n, MemorySegment frame) {
            try {
                callbacks.forward(id, wrap(tensors, n), frame);
                return 0;
            } catch (Throwable t) {
                return fail(frame, t);
            }
        }

        static int backward(long id, MemorySegment tensors, long n, MemorySegment frame) {
            try {
                callbacks.backward(id, wrap(tensors, n), frame);
                return 0;
            } catch (Throwable t) {
                return fail(frame, t);
            }
        }

        static void release(long id) {
            try {
                callbacks.release(id);
            } catch (Throwable t) {
                org.slf4j.LoggerFactory.getLogger(FunctionOps.class).error("Failed to release an autograd call", t);
            }
        }

        private static int fail(MemorySegment frame, Throwable t) {
            try (Arena arena = Arena.ofConfined()) {
                B.FAIL.invokeExact(frame, arena.allocateFrom(t.toString()));
            } catch (Throwable ignored) {
                // The native side reports a failure without a message.
            }
            return 1;
        }
    }

    private static Tensor[] wrap(MemorySegment handles, long n) {
        MemorySegment array = handles.reinterpret(n * ADDRESS.byteSize());
        Tensor[] tensors = new Tensor[(int) n];
        for (int i = 0; i < n; i++) {
            MemorySegment handle = array.getAtIndex(ADDRESS, i);
            tensors[i] = handle.equals(MemorySegment.NULL) ? null : new Tensor(handle);
        }
        return tensors;
    }

    private static MemorySegment handles(Arena arena, Tensor[] tensors) {
        MemorySegment array = arena.allocate(ADDRESS, Math.max(1, tensors.length));
        for (int i = 0; i < tensors.length; i++) {
            array.setAtIndex(ADDRESS, i, tensors[i] == null ? MemorySegment.NULL : tensors[i].handle());
        }
        return array;
    }

    /**
     * Applies a custom function.
     * @param id the call, passed to the callbacks.
     * @param callbacks the Java side, the same object in every call.
     * @param inputs the inputs.
     * @return the outputs.
     * @throws IllegalStateException if a callback or LibTorch fails.
     */
    public static Tensor[] apply(long id, Callbacks callbacks, Tensor[] inputs) {
        Stubs.callbacks = callbacks;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment outputs = arena.allocate(ADDRESS, MAX_TENSORS);
            int n;
            try {
                n = (int) B.APPLY.invokeExact(id, Stubs.FORWARD, Stubs.BACKWARD, Stubs.RELEASE,
                        handles(arena, inputs), (long) inputs.length, outputs, MAX_TENSORS);
            } catch (Throwable t) {
                throw new IllegalStateException("smile_autograd_function_apply", t);
            } finally {
                java.lang.ref.Reference.reachabilityFence(inputs);
            }
            if (n < 0) {
                throw new IllegalStateException(Native.lastError());
            }
            Tensor[] results = new Tensor[n];
            for (int i = 0; i < n; i++) {
                results[i] = new Tensor(outputs.getAtIndex(ADDRESS, i));
            }
            return results;
        }
    }

    /**
     * Sets the outputs of forward, or the input gradients of backward.
     * @param frame the frame.
     * @param tensors the tensors, where null means none.
     */
    public static void outputs(MemorySegment frame, Tensor[] tensors) {
        hand(B.OUTPUTS, frame, tensors);
    }

    /**
     * Keeps tensors for backward.
     * @param frame the frame of forward.
     * @param tensors the tensors.
     */
    public static void save(MemorySegment frame, Tensor[] tensors) {
        hand(B.SAVE, frame, tensors);
    }

    /**
     * Marks outputs as not differentiable.
     * @param frame the frame of forward.
     * @param tensors the outputs.
     */
    public static void markNonDifferentiable(MemorySegment frame, Tensor[] tensors) {
        hand(B.NON_DIFFERENTIABLE, frame, tensors);
    }

    private static void hand(MethodHandle method, MemorySegment frame, Tensor[] tensors) {
        if (tensors.length > MAX_TENSORS) {
            throw new IllegalArgumentException("More than " + MAX_TENSORS + " tensors");
        }
        try (Arena arena = Arena.ofConfined()) {
            method.invokeExact(frame, handles(arena, tensors), (long) tensors.length);
        } catch (Throwable t) {
            throw new IllegalStateException("custom autograd function", t);
        } finally {
            java.lang.ref.Reference.reachabilityFence(tensors);
        }
    }

    /**
     * Returns the saved tensors.
     * @param frame the frame of backward.
     * @return the tensors, which the caller closes.
     */
    public static Tensor[] saved(MemorySegment frame) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment array = arena.allocate(ADDRESS, MAX_TENSORS);
            int n;
            try {
                n = (int) B.SAVED.invokeExact(frame, array, MAX_TENSORS);
            } catch (Throwable t) {
                throw new IllegalStateException("smile_function_frame_saved", t);
            }
            if (n < 0) {
                throw new IllegalStateException(Native.lastError());
            }
            return wrap(array, n);
        }
    }

    /**
     * Returns whether the gradient of an input is needed.
     * @param frame the frame.
     * @param i the input.
     * @return true if it is needed.
     */
    public static boolean needsInputGrad(MemorySegment frame, int i) {
        try {
            return (int) B.NEEDS_INPUT_GRAD.invokeExact(frame, (long) i) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("smile_function_frame_needs_input_grad", t);
        }
    }

    /**
     * Turns autograd recording on or off on this thread.
     * @param enabled whether to record.
     * @return the previous setting.
     */
    public static boolean setGradEnabled(boolean enabled) {
        try {
            return (int) B.GRAD_MODE.invokeExact(enabled ? 1 : 0) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("smile_grad_mode_set", t);
        }
    }
}
