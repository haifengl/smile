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

import org.junit.jupiter.api.Test;
import smile.deep.layer.EmbeddingLayer;
import smile.deep.layer.LinearLayer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.FunctionOps;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Autograd.grad, double backward, tensor and backward hooks, and anomaly mode.
 *
 * @author Haifeng Li
 */
public class AutogradTest {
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

    private static Tensor leaf(Device device, double... values) {
        return Tensor.of(values).to(device).setRequireGrad(true);
    }

    private static double[] values(Tensor t) {
        return t.to(Device.CPU()).to(ScalarType.Double).contiguous().doubleArray();
    }

    private static double[] grad(Tensor t) {
        return values(t.grad().orElseThrow());
    }

    /** Gradient penalty, which needs the gradient of a gradient. */
    private static void penalty(String name, Device device) {
        try (var fixtures = ParityFixtures.load("autograd")) {
            Tensor x = fixtures.get("in.x").to(device).setRequireGrad(true);
            Tensor w1 = fixtures.get("in.w1").to(device).setRequireGrad(true);
            Tensor w2 = fixtures.get("in.w2").to(device).setRequireGrad(true);
            Tensor hidden = x.matmul(w1);
            Tensor active = switch (name) {
                case "tanh" -> hidden.tanh();
                case "exp" -> hidden.exp();
                default -> new Exp().apply(hidden)[0];
            };
            String golden = name.equals("tanh") ? "tanh" : "exp";
            Tensor y = active.matmul(w2).sum();
            Tensor dx = Autograd.grad(new Tensor[] {y}, new Tensor[] {x}, null, true, true, false)[0];
            assertTrue(dx.getRequireGrad());
            fixtures.assertClose(golden + ".dx", dx.to(Device.CPU()), ParityFixtures.Kind.REDUCTION);
            Tensor penalty = dx.mul(dx).sum(1, false).sqrt().sub(1).pow(2).mean();
            fixtures.assertClose(golden + ".penalty", penalty.reshape(1).to(Device.CPU()),
                    ParityFixtures.Kind.REDUCTION);
            penalty.backward();
            fixtures.assertClose(golden + ".grad.x", x.grad().orElseThrow().to(Device.CPU()),
                    ParityFixtures.Kind.REDUCTION);
            fixtures.assertClose(golden + ".grad.w1", w1.grad().orElseThrow().to(Device.CPU()),
                    ParityFixtures.Kind.REDUCTION);
            fixtures.assertClose(golden + ".grad.w2", w2.grad().orElseThrow().to(Device.CPU()),
                    ParityFixtures.Kind.REDUCTION);
        }
    }

    private static void penalties(Device device) {
        penalty("tanh", device);
        penalty("exp", device);
        penalty("custom", device);
    }

    @Test
    void gradientPenaltyMatchesPyTorch() {
        penalties(Device.CPU());
    }

    @Test
    void gradientPenaltyMatchesPyTorchOnCuda() {
        assumeTrue(CUDA.isAvailable());
        penalties(Device.CUDA());
    }

    @Test
    void gradOptions() {
        Tensor x = leaf(Device.CPU(), 1, 2);
        Tensor unused = leaf(Device.CPU(), 3);
        Tensor y = x.mul(x);

        // A non-scalar needs the gradient of the output; the graph is kept on request.
        Tensor seed = Tensor.of(new double[] {1, 10});
        Tensor[] g = Autograd.grad(new Tensor[] {y}, new Tensor[] {x, unused}, new Tensor[] {seed},
                true, false, true);
        assertArrayEquals(new double[] {2, 40}, values(g[0]), 1E-12);
        assertNull(g[1]);
        assertTrue(x.grad().isEmpty(), "grad() isn't touched");
        assertThrows(RuntimeException.class, () -> Autograd.grad(new Tensor[] {y}, new Tensor[] {x, unused},
                new Tensor[] {seed}, true, false, false));
        assertThrows(RuntimeException.class, () -> Autograd.grad(y, x));

        y.backward(seed, false, false);
        assertArrayEquals(new double[] {2, 40}, grad(x), 1E-12);
        assertThrows(RuntimeException.class, () -> y.backward(seed, false, false), "the graph is freed");
    }

    @Test
    void tensorHooks() {
        hooks(Device.CPU());
    }

    @Test
    void tensorHooksOnCuda() {
        assumeTrue(CUDA.isAvailable());
        hooks(Device.CUDA());
    }

    private static void hooks(Device device) {
        int before = FunctionOps.liveHooks();
        Tensor x = leaf(device, 1, 2);
        Tensor y = x.mul(3);
        y.retainGrad();
        double[][] seen = new double[1][];
        var observe = y.registerHook(g -> {
            seen[0] = values(g);
            return null;
        });
        var scale = x.registerHook(g -> g.mul(10));
        y.sum().backward();
        assertArrayEquals(new double[] {1, 1}, seen[0], 0);
        assertArrayEquals(new double[] {1, 1}, grad(y), 0);
        assertArrayEquals(new double[] {30, 30}, grad(x), 1E-12);

        scale.close();
        scale.close();
        x.zeroGrad(true);
        x.mul(3).sum().backward();
        assertArrayEquals(new double[] {3, 3}, grad(x), 1E-12);

        var broken = x.registerHook(g -> {
            throw new IllegalStateException("broken hook");
        });
        var failure = assertThrows(RuntimeException.class, () -> x.mul(3).sum().backward());
        assertTrue(failure.getMessage().contains("broken hook"), failure.getMessage());
        broken.close();
        observe.close();
        assertEquals(before, FunctionOps.liveHooks());

        // Closing the handle of a closed tensor does nothing.
        Tensor z = leaf(device, 1);
        var handle = z.registerHook(g -> null);
        z.close();
        handle.close();
        assertEquals(before, FunctionOps.liveHooks(), "released with the tensor");
    }

    private static void backwardHooks(Device device) {
        var linear = new LinearLayer(2, 2);
        var model = new SequentialBlock(linear);
        model.to(device);
        Tensor x = Tensor.of(new float[] {1, 2}, 1, 2).to(device).setRequireGrad(true);
        float[][] seen = new float[2][];
        var handle = linear.registerFullBackwardHook((layer, gradInput, gradOutput) -> {
            assertSame(linear, layer);
            seen[0] = gradInput.to(Device.CPU()).floatArray();
            seen[1] = gradOutput.to(Device.CPU()).floatArray();
            return gradInput.mul(2);
        });
        model.apply(x).sum().backward();
        assertArrayEquals(new float[] {1, 1}, seen[1], 0);
        assertArrayEquals(new float[] {(float) (2 * seen[0][0]), 2 * seen[0][1]}, x.grad().orElseThrow()
                .to(Device.CPU()).floatArray(), 1E-6f);
        // The parameters have their gradient.
        assertTrue(linear.parameters().stream().allMatch(p -> p.grad().isPresent()));
        handle.close();

        // An input without gradient still gives the output gradient.
        boolean[] called = {false};
        linear.registerFullBackwardHook((layer, gradInput, gradOutput) -> {
            called[0] = true;
            assertNull(gradInput);
            assertNotNull(gradOutput);
            return null;
        });
        model.apply(x.detach()).sum().backward();
        assertTrue(called[0]);
    }

    @Test
    void fullBackwardHooks() {
        backwardHooks(Device.CPU());
    }

    @Test
    void fullBackwardHooksOnCuda() {
        assumeTrue(CUDA.isAvailable());
        backwardHooks(Device.CUDA());
    }

    @Test
    void backwardHookWithIntegerInput() {
        var embedding = new EmbeddingLayer(4, 2);
        double[] sum = {0};
        embedding.registerFullBackwardHook((layer, gradInput, gradOutput) -> {
            assertNull(gradInput);
            sum[0] = values(gradOutput)[0];
            return null;
        });
        embedding.apply(Tensor.of(new long[] {1, 3}, 2)).sum().backward();
        assertEquals(1, sum[0], 0);
        assertTrue(embedding.parameters().getFirst().grad().isPresent());
    }

    @Test
    void anomalyDetectionNamesTheOperator() {
        Tensor x = leaf(Device.CPU(), -1);
        // The gradient of sqrt at a negative number is NaN.
        x.sqrt().sum().backward();
        assertTrue(Double.isNaN(grad(x)[0]));
        try (var anomaly = Autograd.detectAnomaly(true)) {
            var failure = assertThrows(RuntimeException.class, () -> x.sqrt().sum().backward());
            assertTrue(failure.getMessage().contains("Sqrt") && failure.getMessage().contains("nan"),
                    failure.getMessage());
        }
        x.zeroGrad(true);
        x.sqrt().sum().backward();
    }
}
