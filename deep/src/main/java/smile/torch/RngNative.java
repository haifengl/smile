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
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * Bindings of the random generator functions of {@code smile_torch}, looked up by symbol.
 *
 * @author Haifeng Li
 */
public final class RngNative {
    private static final Linker LINKER = Linker.nativeLinker();

    public static final MethodHandle CREATE = h("smile_generator_create", FunctionDescriptor.of(ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
    public static final MethodHandle DEFAULT = h("smile_generator_default", FunctionDescriptor.of(ValueLayout.ADDRESS,
            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    public static final MethodHandle FREE = h("smile_generator_free",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    public static final MethodHandle MANUAL_SEED = h("smile_generator_manual_seed",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    public static final MethodHandle INITIAL_SEED = h("smile_generator_initial_seed",
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
    public static final MethodHandle GET_STATE = h("smile_generator_get_state",
            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
    public static final MethodHandle SET_STATE = h("smile_generator_set_state",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
    public static final MethodHandle SET_DETERMINISTIC = h("smile_set_deterministic",
            FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    public static final MethodHandle IS_DETERMINISTIC = h("smile_is_deterministic",
            FunctionDescriptor.of(ValueLayout.JAVA_INT));

    private RngNative() {
    }

    private static MethodHandle h(String name, FunctionDescriptor d) {
        return smile_torch_h.SYMBOL_LOOKUP.find(name).map(s -> LINKER.downcallHandle(s, d)).orElse(null);
    }

    /** Returns true if the loaded native library has the generator functions. */
    public static boolean isAvailable() {
        return CREATE != null;
    }

    /** Throws if the loaded native library does not have the generator functions. */
    public static void require() {
        if (!isAvailable()) {
            throw new UnsupportedOperationException("random generators are not available in this build of smile_torch");
        }
    }

    /** Returns the message of the last native error. */
    public static String lastError() {
        MemorySegment p = smile_torch_h.smile_last_error();
        return p.equals(MemorySegment.NULL) ? "unknown error" : p.reinterpret(Long.MAX_VALUE).getString(0);
    }
}
