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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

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

        static final MethodHandle GRAD = h("smile_autograd_grad", FunctionDescriptor.of(JAVA_INT,
                ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
        static final MethodHandle BACKWARD_EX = h("smile_tensor_backward_ex",
                FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT));
        static final MethodHandle RETAIN_GRAD = h("smile_tensor_retain_grad", FunctionDescriptor.ofVoid(ADDRESS));
        static final MethodHandle REGISTER_HOOK = h("smile_tensor_register_hook",
                FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS));
        static final MethodHandle REMOVE_HOOK = h("smile_tensor_remove_hook",
                FunctionDescriptor.ofVoid(ADDRESS, JAVA_LONG));
        static final MethodHandle SET_ANOMALY = h("smile_autograd_set_anomaly",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));
        static final MethodHandle CHECKPOINT_VALID = h("smile_autograd_is_checkpoint_valid",
                FunctionDescriptor.of(JAVA_INT));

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

        static final MemorySegment HOOK = call("hook");
        static final MemorySegment RELEASE_HOOK = stub("releaseHook",
                MethodType.methodType(void.class, long.class), FunctionDescriptor.ofVoid(JAVA_LONG));

        static int hook(long id, MemorySegment tensors, long n, MemorySegment frame) {
            try {
                runHook(id, wrap(tensors, n)[0], frame);
                return 0;
            } catch (Throwable t) {
                return fail(frame, t);
            }
        }

        static void releaseHook(long id) {
            HOOKS.remove(id);
        }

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

    private static final ConcurrentHashMap<Long, Function<Tensor, Tensor>> HOOKS = new ConcurrentHashMap<>();
    private static final AtomicLong HOOK_IDS = new AtomicLong();

    private static void runHook(long id, Tensor grad, MemorySegment frame) {
        AutoScope scope = new AutoScope();
        scope.add(grad);
        Tensor.push(scope);
        try {
            Function<Tensor, Tensor> hook = HOOKS.get(id);
            Tensor replaced = hook == null ? null : hook.apply(grad);
            if (replaced != null) outputs(frame, new Tensor[] {replaced});
        } finally {
            Tensor.pop();
        }
    }

    /**
     * Registers a hook on the gradient of a tensor.
     * @param tensor the tensor handle.
     * @param hook returns a replacement of the gradient, or null to keep it.
     * @return the position of the hook.
     */
    public static long registerHook(MemorySegment tensor, Function<Tensor, Tensor> hook) {
        long id = HOOK_IDS.incrementAndGet();
        HOOKS.put(id, hook);
        long position;
        try {
            position = (long) B.REGISTER_HOOK.invokeExact(tensor, id, Stubs.HOOK, Stubs.RELEASE_HOOK);
        } catch (Throwable t) {
            HOOKS.remove(id);
            throw new IllegalStateException("smile_tensor_register_hook", t);
        }
        if (position < 0) {
            HOOKS.remove(id);
            throw new IllegalStateException(Native.lastError());
        }
        return position;
    }

    /**
     * Removes a hook.
     * @param tensor the tensor handle.
     * @param position the position returned by {@link #registerHook}.
     */
    public static void removeHook(MemorySegment tensor, long position) {
        try {
            B.REMOVE_HOOK.invokeExact(tensor, position);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_tensor_remove_hook", t);
        }
        checkError();
    }

    /** The number of hooks alive, for tests. @return the count. */
    public static int liveHooks() {
        return HOOKS.size();
    }

    /**
     * {@code torch.autograd.grad}.
     * @param outputs the outputs.
     * @param inputs the inputs.
     * @param gradOutputs the gradients of the outputs, or null.
     * @param retainGraph whether to keep the graph.
     * @param createGraph whether to record the gradient computation.
     * @param allowUnused whether an input may be unused.
     * @return the gradients, null for unused inputs.
     */
    public static Tensor[] grad(Tensor[] outputs, Tensor[] inputs, Tensor[] gradOutputs,
                                boolean retainGraph, boolean createGraph, boolean allowUnused) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment results = arena.allocate(ADDRESS, Math.max(1, inputs.length));
            MemorySegment seeds = gradOutputs == null ? MemorySegment.NULL : handles(arena, gradOutputs);
            int rc;
            try {
                rc = (int) B.GRAD.invokeExact(handles(arena, outputs), (long) outputs.length,
                        handles(arena, inputs), (long) inputs.length,
                        seeds,
                        retainGraph ? 1 : 0, createGraph ? 1 : 0, allowUnused ? 1 : 0, results);
            } catch (Throwable t) {
                throw new IllegalStateException("smile_autograd_grad", t);
            } finally {
                java.lang.ref.Reference.reachabilityFence(outputs);
                java.lang.ref.Reference.reachabilityFence(inputs);
                java.lang.ref.Reference.reachabilityFence(gradOutputs);
            }
            if (rc < 0) {
                throw new IllegalStateException(Native.lastError());
            }
            return wrap(results, inputs.length);
        }
    }

    /**
     * {@code Tensor.backward} with options.
     * @param tensor the tensor handle.
     * @param gradient the gradient handle, or NULL for a scalar.
     * @param retainGraph whether to keep the graph.
     * @param createGraph whether to record the gradient computation.
     */
    public static void backward(MemorySegment tensor, MemorySegment gradient,
                                boolean retainGraph, boolean createGraph) {
        try {
            B.BACKWARD_EX.invokeExact(tensor, gradient, retainGraph ? 1 : 0, createGraph ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_tensor_backward_ex", t);
        }
        checkError();
    }

    /**
     * Keeps the gradient of a non-leaf tensor.
     * @param tensor the tensor handle.
     */
    public static void retainGrad(MemorySegment tensor) {
        try {
            B.RETAIN_GRAD.invokeExact(tensor);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_tensor_retain_grad", t);
        }
        checkError();
    }

    /**
     * Sets anomaly detection for all threads.
     * @param enabled whether to detect anomalies.
     * @param checkNan whether a NaN gradient is an error.
     * @return the previous enabled (bit 0) and check_nan (bit 1).
     */
    public static int setAnomaly(boolean enabled, boolean checkNan) {
        try {
            return (int) B.SET_ANOMALY.invokeExact(enabled ? 1 : 0, checkNan ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_autograd_set_anomaly", t);
        }
    }

    /**
     * In backward: returns whether {@code backward()}, rather than {@code autograd.grad}, is running.
     * @return true under {@code backward()}.
     */
    public static boolean isCheckpointValid() {
        try {
            return (int) B.CHECKPOINT_VALID.invokeExact() != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("smile_autograd_is_checkpoint_valid", t);
        }
    }

    private static void checkError() {
        String error = Native.lastError();
        if (!error.isEmpty()) {
            throw new IllegalStateException(error);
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
