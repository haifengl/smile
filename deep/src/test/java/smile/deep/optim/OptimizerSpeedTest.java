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
package smile.deep.optim;

import java.lang.foreign.MemorySegment;
import java.util.function.Function;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.CUDA;
import smile.deep.Optimizer;
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static smile.torch.smile_torch_h.*;

/**
 * Step time against the native optimizers on a parameter set of about the size of ResNet-50 (21M parameters in
 * 108 tensors).
 *
 * @author Haifeng Li
 */
public class OptimizerSpeedTest {
    private static SequentialBlock net() {
        var net = new SequentialBlock();
        for (int i = 0; i < 54; i++) net.add(Layer.linear(630, 630));
        net.to(Device.CUDA());
        for (Tensor p : net.parameters()) {
            p.setRequireGrad(true);
            try (var sum = p.sum()) {
                sum.backward();   // any gradient will do; the step is what is timed
            }
        }
        return net;
    }

    private static double millis(Runnable step, Tensor probe) {
        for (int i = 0; i < 20; i++) step.run();
        sync(probe);
        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) step.run();
        sync(probe);
        return (System.nanoTime() - start) / 1E8;
    }

    /** Reading a value waits for the queued kernels. */
    private static void sync(Tensor probe) {
        try (var sum = probe.sum()) {
            sum.floatValue();
        }
    }

    private static void compare(String name, Function<MemorySegment, MemorySegment> nativeFactory,
                                Function<SequentialBlock, Optimizer> javaFactory) {
        var reference = net();
        var net = net();
        MemorySegment params = smile_module_parameters(reference.module());
        MemorySegment optimizer = nativeFactory.apply(params);
        smile_tensor_vec_free(params);
        try (var java = javaFactory.apply(net)) {
            double nativeMillis = millis(() -> smile_optimizer_step(optimizer), reference.parameters().getFirst());
            double javaMillis = millis(java::step, net.parameters().getFirst());
            System.out.printf("%s step: native %.2f ms, java %.2f ms%n", name, nativeMillis, javaMillis);
            assertTrue(javaMillis <= 1.2 * nativeMillis + 0.5,
                    name + ": java " + javaMillis + " ms, native " + nativeMillis + " ms");
        } finally {
            smile_optimizer_free(optimizer);
        }
    }

    @Test
    @Tag("cuda")
    void testGivenCudaThenStepIsNotSlowerThanNative() {
        assumeTrue(CUDA.isAvailable(), "CUDA is not available");
        compare("SGD", p -> smile_sgd_create(p, 0.01, 0.9, 1E-4, 0, 0),
                m -> Optimizer.sgd(m, 0.01).option("momentum", 0.9).weightDecay(1E-4).build());
        compare("Adam", p -> smile_adam_create(p, 1E-3, 0.9, 0.999, 1E-8, 0, 0), m -> Optimizer.adam(m, 1E-3).build());
        compare("AdamW", p -> smile_adamw_create(p, 1E-3, 0.9, 0.999, 1E-8, 0.01, 0),
                m -> Optimizer.adamW(m, 1E-3).build());
        compare("RMSprop", p -> smile_rmsprop_create(p, 1E-3, 0.99, 1E-8, 0, 0, 0),
                m -> Optimizer.rmsprop(m, 1E-3).option("alpha", 0.99).build());
    }
}
