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
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.LinkedHashMap;
import java.util.Map;
import smile.deep.tensor.Tensor;

/**
 * Lists and loads the named tensors (parameters and buffers) of a native module. Functions are bound by symbol lookup,
 * so a {@code smile_torch} build without them fails with {@link UnsupportedOperationException}.
 *
 * @author Haifeng Li
 */
public final class NamedTensors {
    private NamedTensors() {
    }

    private static final class B {
        static final Linker L = Linker.nativeLinker();
        static final MethodHandle NAMED = h("smile_module_named_tensors",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        static final MethodHandle PARAMETERS = h("smile_module_named_parameters",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        static final MethodHandle BUFFERS = h("smile_module_named_buffers",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        static final MethodHandle ZERO_GRAD = h("smile_tensor_zero_grad",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        static final MethodHandle DATA_PTR = h("smile_tensor_data_ptr",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
        static final MethodHandle SIZE = h("smile_named_tensors_size",
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        static final MethodHandle NAME = h("smile_named_tensors_name",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        static final MethodHandle TENSOR = h("smile_named_tensors_tensor",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        static final MethodHandle FREE = h("smile_named_tensors_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        static final MethodHandle LOAD = h("smile_module_load_weights", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

        private static MethodHandle h(String name, FunctionDescriptor d) {
            return smile_torch_h.SYMBOL_LOOKUP.find(name).map(s -> L.downcallHandle(s, d)).orElse(null);
        }
    }

    /**
     * Returns true if the loaded {@code smile_torch} build provides the named-tensor functions.
     *
     * @return true if available.
     */
    public static boolean available() {
        return B.NAMED != null && B.LOAD != null;
    }

    private static void require() {
        if (B.NAMED == null || B.LOAD == null) {
            throw new UnsupportedOperationException("smile_module_named_tensors is not available in this build of smile_torch");
        }
    }

    private static String lastError() {
        MemorySegment p = smile_torch_h.smile_last_error();
        return p.equals(MemorySegment.NULL) ? "unknown error" : p.reinterpret(Long.MAX_VALUE).getString(0);
    }

    /** Detached views of the parameters and, optionally, the buffers of a module and its descendants. */
    public static Map<String, Tensor> list(MemorySegment module, boolean includeBuffers) {
        require();
        return read("smile_module_named_tensors", B.NAMED, module, includeBuffers ? 1 : 0, true);
    }

    /** The parameters of a module, not detached. */
    public static Map<String, Tensor> parameters(MemorySegment module, boolean recurse) {
        return read("smile_module_named_parameters", B.PARAMETERS, module, recurse ? 1 : 0, false);
    }

    /** The buffers of a module. */
    public static Map<String, Tensor> buffers(MemorySegment module, boolean recurse) {
        return read("smile_module_named_buffers", B.BUFFERS, module, recurse ? 1 : 0, false);
    }

    private static Map<String, Tensor> read(String function, MethodHandle method, MemorySegment module, int flag,
                                            boolean detach) {
        if (method == null) {
            throw new UnsupportedOperationException(function + " is not available in this build of smile_torch");
        }
        try {
            MemorySegment v = (MemorySegment) method.invokeExact(module, flag);
            if (v.equals(MemorySegment.NULL)) {
                throw new IllegalStateException(function + ": " + lastError());
            }
            try {
                long n = (long) B.SIZE.invokeExact(v);
                Map<String, Tensor> map = new LinkedHashMap<>();
                for (long i = 0; i < n; i++) {
                    MemorySegment name = (MemorySegment) B.NAME.invokeExact(v, i);
                    MemorySegment handle = (MemorySegment) B.TENSOR.invokeExact(v, i);
                    Tensor t = new Tensor(handle);
                    String key = name.reinterpret(Long.MAX_VALUE).getString(0);
                    if (detach) {
                        map.put(key, t.detach());
                        t.close();
                    } else {
                        map.put(key, t);
                    }
                }
                return map;
            } finally {
                B.FREE.invokeExact(v);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException(function, t);
        }
    }

    /** Clears the gradient of a leaf tensor. */
    public static void zeroGrad(MemorySegment tensor, boolean setToNone) {
        if (B.ZERO_GRAD == null) {
            throw new UnsupportedOperationException("smile_tensor_zero_grad is not available in this build of smile_torch");
        }
        try {
            B.ZERO_GRAD.invokeExact(tensor, setToNone ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_tensor_zero_grad", t);
        }
    }

    /** The address of the data of a tensor on any device, or 0 if the native library cannot tell. */
    public static long dataAddress(MemorySegment tensor) {
        if (B.DATA_PTR == null) return 0;
        try {
            return ((MemorySegment) B.DATA_PTR.invokeExact(tensor)).address();
        } catch (Throwable t) {
            throw new IllegalStateException("smile_tensor_data_ptr", t);
        }
    }

    public static void load(MemorySegment module, Map<String, Tensor> tensors, boolean strict) {
        require();
        try (Arena arena = Arena.ofConfined()) {
            int n = tensors.size();
            MemorySegment names = arena.allocate(ValueLayout.ADDRESS, Math.max(1, n));
            MemorySegment handles = arena.allocate(ValueLayout.ADDRESS, Math.max(1, n));
            int i = 0;
            for (var e : tensors.entrySet()) {
                names.setAtIndex(ValueLayout.ADDRESS, i, arena.allocateFrom(e.getKey()));
                handles.setAtIndex(ValueLayout.ADDRESS, i, e.getValue().handle());
                i++;
            }
            int rc = (int) B.LOAD.invokeExact(module, names, handles, (long) n, strict ? 1 : 0);
            if (rc != 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("smile_module_load_weights", t);
        }
    }
}
