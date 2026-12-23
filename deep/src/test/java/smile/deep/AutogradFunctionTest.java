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
package smile.deep;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import smile.deep.tensor.Device;
import smile.deep.tensor.GradCheck;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.FunctionOps;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Custom autograd functions: gradients, failures, the release of their state, recomputation
 * inside backward, and a stress test of the callbacks.
 *
 * @author Haifeng Li
 */
public class AutogradFunctionTest {
    /** exp, which saves its output: the case that leaks if the output is held by Java. */
    private static final class Exp extends AutogradFunction {
        @Override
        protected Tensor[] forward(Context context, Tensor... inputs) {
            Tensor y = inputs[0].exp();
            context.saveForBackward(y);
            return new Tensor[] {y};
        }

        @Override
        protected Tensor[] backward(Context context, Tensor... grads) {
            return new Tensor[] {grads[0].mul(context.saved()[0])};
        }
    }

    /** x * y * factor, and no gradient for an unused third input. */
    private static final class Product extends AutogradFunction {
        final double factor;

        Product(double factor) {
            this.factor = factor;
        }

        @Override
        protected Tensor[] forward(Context context, Tensor... inputs) {
            context.saveForBackward(inputs[0], inputs[1]);
            context.setAttribute(factor);
            return new Tensor[] {inputs[0].mul(inputs[1]).mul(factor)};
        }

        @Override
        protected Tensor[] backward(Context context, Tensor... grads) {
            Tensor[] saved = context.saved();
            double f = (Double) context.attribute();
            Tensor dx = context.needsInputGrad(0) ? grads[0].mul(saved[1]).mul(f) : null;
            Tensor dy = context.needsInputGrad(1) ? grads[0].mul(saved[0]).mul(f) : null;
            return new Tensor[] {dx, dy, null};
        }
    }

    /** Checkpointing in miniature: forward keeps only the input, backward recomputes. */
    private static final class Recompute extends AutogradFunction {
        @Override
        protected Tensor[] forward(Context context, Tensor... inputs) {
            context.saveForBackward(inputs[0]);
            return new Tensor[] {inputs[0].tanh().exp()};
        }

        @Override
        protected Tensor[] backward(Context context, Tensor... grads) {
            boolean previous = FunctionOps.setGradEnabled(true);
            try {
                Tensor x = context.saved()[0].detach().setRequireGrad(true);
                // A backward inside a backward.
                x.tanh().exp().mul(grads[0]).sum().backward();
                return new Tensor[] {x.grad().orElseThrow()};
            } finally {
                FunctionOps.setGradEnabled(previous);
            }
        }
    }

    private static Tensor leaf(Device device, double... values) {
        return Tensor.of(values, values.length).to(device).setRequireGrad(true);
    }

    private static double[] grad(Tensor x) {
        return x.grad().orElseThrow().to(Device.CPU()).copy().doubleArray();
    }

    @Test
    void gradientsMatchFiniteDifferences() {
        long[][] shapes = {{2, 3}, {2, 3}, {1}};
        double[][] data = {GradCheck.values(6, 1, -1, 1), GradCheck.values(6, 2, -1, 1), {1}};
        GradCheck.check(t -> new Exp().apply(t[0])[0], new long[][] {shapes[0]}, new double[][] {data[0]});
        GradCheck.check(t -> new Product(3).apply(t[0], t[1], Tensor.ones(1))[0],
                new long[][] {shapes[0], shapes[1]}, new double[][] {data[0], data[1]});
        GradCheck.check(t -> new Recompute().apply(t[0])[0], new long[][] {shapes[0]}, new double[][] {data[0]});
    }

    private static void verifyDevice(Device device) {
        Tensor x = leaf(device, 0, 1);
        Tensor y = leaf(device, 2, 3);
        new Exp().apply(x)[0].sum().backward();
        assertArrayEquals(new double[] {1, Math.E}, grad(x), 1E-12);
        x.zeroGrad(true);
        new Product(2).apply(x, y, Tensor.ones(2).to(device))[0].sum().backward();
        assertArrayEquals(new double[] {4, 6}, grad(x), 1E-12);
        assertArrayEquals(new double[] {0, 2}, grad(y), 1E-12);
        x.zeroGrad(true);
        new Recompute().apply(x)[0].sum().backward();
        double tanh = Math.tanh(1);
        assertArrayEquals(new double[] {1, Math.exp(tanh) * (1 - tanh * tanh)}, grad(x), 1E-12);
    }

    @Test
    void gradientsFlowOnCpu() {
        verifyDevice(Device.CPU());
    }

    @Test
    void gradientsFlowOnCuda() {
        assumeTrue(CUDA.isAvailable());
        verifyDevice(Device.CUDA());
    }

    @Test
    void cudaBackwardCallsBackFromAThreadOfTheEngine() {
        assumeTrue(CUDA.isAvailable());
        var thread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var function = new AutogradFunction() {
            @Override
            protected Tensor[] forward(Context context, Tensor... inputs) {
                return new Tensor[] {inputs[0].add(1.0)};
            }

            @Override
            protected Tensor[] backward(Context context, Tensor... grads) {
                thread.set(Thread.currentThread());
                return new Tensor[] {grads[0]};
            }
        };
        function.apply(leaf(Device.CUDA(), 1))[0].sum().backward();
        System.out.println("CUDA backward thread: " + thread.get());
        assertNotSame(Thread.currentThread(), thread.get());
    }

    private static AutogradFunction failing(boolean inForward, int gradients) {
        return new AutogradFunction() {
            @Override
            protected Tensor[] forward(Context context, Tensor... inputs) {
                if (inForward) throw new IllegalStateException("broken forward");
                return new Tensor[] {inputs[0].add(1.0)};
            }

            @Override
            protected Tensor[] backward(Context context, Tensor... grads) {
                if (gradients < 0) throw new IllegalStateException("broken backward");
                return new Tensor[gradients];
            }
        };
    }

    private static void verifyFailures(Device device) {
        Tensor x = leaf(device, 1, 2);
        var forward = assertThrows(RuntimeException.class, () -> failing(true, 1).apply(x));
        assertTrue(forward.getMessage().contains("broken forward"), forward.getMessage());

        var backward = assertThrows(RuntimeException.class, () -> failing(false, -1).apply(x)[0].sum().backward());
        assertTrue(backward.getMessage().contains("broken backward"), backward.getMessage());

        // The number of gradients doesn't match the number of inputs.
        for (int n : new int[] {0, 2}) {
            var count = assertThrows(RuntimeException.class, () -> failing(false, n).apply(x)[0].sum().backward());
            assertTrue(count.getMessage().contains("for 1 inputs"), count.getMessage());
        }

        // Autograd still works.
        new Exp().apply(x)[0].sum().backward();
        assertEquals(Math.E, grad(x)[0], 1E-12);
    }

    @Test
    void failuresSurfaceAsExceptions() {
        verifyFailures(Device.CPU());
    }

    @Test
    void failuresSurfaceAsExceptionsOnCuda() {
        assumeTrue(CUDA.isAvailable());
        verifyFailures(Device.CUDA());
    }

    @Test
    void graphsReleaseTheirState() {
        int before = AutogradFunction.live();
        Tensor x = leaf(Device.CPU(), 1, 2);
        try (AutoScope scope = new AutoScope()) {
            Tensor y = new Exp().apply(x)[0];
            scope.add(y);
            assertEquals(before + 1, AutogradFunction.live());
            Tensor loss = scope.add(y.sum());
            loss.backward();
        }
        assertEquals(before, AutogradFunction.live(), "after backward");

        try (AutoScope scope = new AutoScope()) {
            scope.add(new Exp().apply(x)[0]);
        }
        assertEquals(before, AutogradFunction.live(), "without backward");

        // Without a graph nothing is kept.
        try (var guard = Tensor.noGradGuard(); AutoScope scope = new AutoScope()) {
            scope.add(new Exp().apply(x)[0]);
            assertEquals(before, AutogradFunction.live(), "without autograd");
        }
    }

    /** A chain of three functions, forward and backward, with the tensors closed at once. */
    private static void iterate(Tensor x, int iterations) {
        var exp = new Exp();
        var product = new Product(1);
        var recompute = new Recompute();
        Tensor one = Tensor.ones(2).to(ScalarType.Double).to(x.device());
        double expected = Double.NaN;
        for (int i = 0; i < iterations; i++) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor h = exp.apply(x)[0];
                h = product.apply(h, one, one)[0];
                recompute.apply(h)[0].sum().backward();
                if (i % 1000 == 0) {
                    double value = grad(x)[0];
                    if (i == 0) expected = value;
                    else assertEquals(expected, value, 1E-9, "iteration " + i);
                    System.gc();
                }
                x.zeroGrad(true);
            } finally {
                Tensor.pop();
            }
        }
    }

    /** 100,000 applications of each of the three functions, split over several threads. */
    private static void stress(Device device) throws Exception {
        int before = AutogradFunction.live();
        int threads = 4;
        long start = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> iterate(leaf(device, 0.1, 0.2), 25_000)));
            }
            for (var future : futures) future.get();
        }
        System.out.printf("%s: 100,000 iterations of 3 functions on %d threads in %.1f s%n",
                device.type(), threads, (System.nanoTime() - start) / 1E9);
        for (int i = 0; i < 50 && AutogradFunction.live() > before; i++) {
            System.gc();
            Thread.sleep(100);
        }
        assertTrue(AutogradFunction.live() <= before, "graphs not released: " + AutogradFunction.live());
    }

    @Test
    @Timeout(600)
    void stressOnCpu() throws Exception {
        stress(Device.CPU());
    }

    @Test
    @Timeout(600)
    void stressOnCuda() throws Exception {
        assumeTrue(CUDA.isAvailable());
        long allocated = CUDA.allocatorStats(0)[0];
        stress(Device.CUDA());
        assertTrue(CUDA.allocatorStats(0)[0] - allocated < 1 << 20, "GPU memory grew");
    }
}
