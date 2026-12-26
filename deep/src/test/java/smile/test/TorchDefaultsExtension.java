/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.test;

import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.smile_torch_h;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Restores the process-wide torch state around every test class. Loading a
 * model on a GPU sets the default dtype to bfloat16 and may set the default
 * tensor options; all test classes share one JVM, so without this a later class
 * builds its layers in the wrong precision. It also returns unused GPU memory,
 * which models of earlier classes hold until they are collected.
 *
 * <p>Registered by ServiceLoader, see {@code junit-platform.properties}.
 *
 * @author Haifeng Li
 */
public class TorchDefaultsExtension implements BeforeAllCallback, AfterAllCallback {
    @Override
    public void beforeAll(ExtensionContext context) {
        reset();
    }

    @Override
    public void afterAll(ExtensionContext context) {
        reset();
        releaseGpuMemory();
    }

    private static void releaseGpuMemory() {
        try {
            if (smile_torch_h.smile_cuda_is_available() != 0) {
                System.gc();    // closes the tensors that are no longer referenced
                smile_torch_h.smile_cuda_empty_cache();
            }
        } catch (UnsatisfiedLinkError | ExceptionInInitializerError | NoClassDefFoundError ex) {
            // No native LibTorch.
        }
    }

    private static void reset() {
        try {
            smile_torch_h.smile_set_default_dtype(ScalarType.Float.code());
            Tensor.setDefaultOptions(null);
        } catch (UnsatisfiedLinkError | ExceptionInInitializerError | NoClassDefFoundError ex) {
            // No native LibTorch: the tests that need it report this themselves.
        }
    }
}
