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
import smile.deep.tensor.Device;
import smile.torch.RngNative;
import smile.torch.smile_torch_h;

/**
 * Process-wide LibTorch information and random number control.
 *
 * <p>Reproducibility: after {@link #manualSeed} the same sequence of operations on CPU, with the same thread count and
 * LibTorch build, produces the same numbers (including dropout and initialization). On CUDA the random streams are
 * reproducible too, but many kernels (atomic additions in scatter, index-add and interpolation gradients, some cuDNN
 * and matrix multiplication paths) do not sum in a fixed order. {@link #useDeterministicAlgorithms} selects
 * deterministic kernels where they exist and raises an error otherwise; CUDA matrix multiplication additionally needs
 * the environment variable {@code CUBLAS_WORKSPACE_CONFIG=:4096:8} set before the process starts. Results are not
 * reproducible across LibTorch releases, devices or platforms.
 *
 * @author Haifeng Li
 */
public interface Torch {
    /**
     * Returns the version of the LibTorch that the native library was compiled against.
     * @return the version string, e.g. {@code "2.16.0"}.
     */
    static String libtorchVersion() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(ValueLayout.JAVA_BYTE, 64);
            if (smile_torch_h.smile_torch_version(buf, 64) != 0) {
                throw new IllegalStateException("smile_torch_version failed");
            }
            return buf.getString(0);
        }
    }

    /**
     * Seeds the global generators of the CPU and of all CUDA devices.
     * @param seed the seed.
     */
    static void manualSeed(long seed) {
        smile_torch_h.smile_manual_seed(seed);
    }

    /**
     * Returns the seed of the global CPU generator.
     * @return the seed.
     */
    static long initialSeed() {
        try (Generator global = Generator.global(Device.CPU())) {
            return global.initialSeed();
        }
    }

    /**
     * Captures the state of the global generator of a device.
     * @param device the device.
     * @return the state.
     */
    static byte[] rngState(Device device) {
        try (Generator global = Generator.global(device)) {
            return global.state();
        }
    }

    /**
     * Restores the state of the global generator of a device.
     * @param device the device.
     * @param state a state returned by {@link #rngState} for the same device type.
     */
    static void setRngState(Device device, byte[] state) {
        try (Generator global = Generator.global(device)) {
            global.setState(state);
        }
    }

    /**
     * Turns deterministic algorithms on or off. When on, an operator without a deterministic implementation fails.
     * @param on true to require deterministic algorithms.
     */
    static void useDeterministicAlgorithms(boolean on) {
        useDeterministicAlgorithms(on, false);
    }

    /**
     * Turns deterministic algorithms on or off.
     * @param on true to use deterministic algorithms.
     * @param warnOnly true to warn, rather than fail, on an operator without a deterministic implementation.
     */
    static void useDeterministicAlgorithms(boolean on, boolean warnOnly) {
        RngNative.require();
        try {
            RngNative.SET_DETERMINISTIC.invokeExact(on ? 1 : 0, warnOnly ? 1 : 0);
        } catch (Throwable t) {
            throw new IllegalStateException("smile_set_deterministic", t);
        }
    }

    /**
     * Returns true if deterministic algorithms are on.
     * @return true if deterministic algorithms are on.
     */
    static boolean isDeterministic() {
        RngNative.require();
        try {
            return (int) RngNative.IS_DETERMINISTIC.invokeExact() != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("smile_is_deterministic", t);
        }
    }
}
