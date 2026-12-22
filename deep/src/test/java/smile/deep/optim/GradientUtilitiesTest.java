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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import smile.deep.CUDA;
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gradient clipping and the moving average of weights.
 *
 * @author Haifeng Li
 */
public class GradientUtilitiesTest {
    private static List<Device> devices() {
        return CUDA.isAvailable() ? List.of(Device.CPU(), Device.CUDA()) : List.of(Device.CPU());
    }

    /** A parameter whose gradient is the given tensor. */
    private static Tensor parameter(Tensor grad, Device device) {
        var g = grad.to(device);
        var p = g.mul(0.0).setRequireGrad(true);
        try (var product = p.mul(g); var sum = product.sum()) {
            sum.backward();
        }
        return p;
    }

    private static void assertGolden(ParityFixtures fixtures, String name, Tensor actual) {
        try (var host = actual.to(Device.CPU())) {
            fixtures.assertClose(name, host, ParityFixtures.Kind.ELEMENTWISE);
        }
    }

    @ParameterizedTest
    @CsvSource({"l2,1.0,2", "l1,2.0,1", "l3,0.5,3", "inf,0.25,Infinity", "loose,1000,2"})
    void testGivenPyTorchGoldenThenClipNormMatches(String name, double maxNorm, double normType) {
        for (Device device : devices()) {
            try (var fixtures = ParityFixtures.load("gradients")) {
                var params = List.of(parameter(fixtures.get("grad0"), device), parameter(fixtures.get("grad1"), device),
                        parameter(fixtures.get("grad2"), device));
                var frozen = Tensor.ones(2).to(device);   // no gradient
                var all = new java.util.ArrayList<>(params);
                all.add(frozen);
                try (var total = GradClip.clipNorm(all, maxNorm, normType, true);
                     var flat = total.reshape(1)) {
                    assertGolden(fixtures, name + ".total", flat);
                }
                for (int i = 0; i < 3; i++) {
                    assertGolden(fixtures, name + "." + i, params.get(i).grad().orElseThrow());
                }
            }
        }
    }

    @Test
    void testGivenNonFiniteGradientThenClipNormFailsOnlyIfAsked() {
        var p = parameter(Tensor.of(new float[]{Float.NaN, 1}, 2), Device.CPU());
        assertThrows(IllegalStateException.class, () -> GradClip.clipNorm(List.of(p), 1, 2, true));
        assertEquals(1f, p.grad().orElseThrow().floatArray()[1]);
        try (var total = GradClip.clipNorm(List.of(p), 1, 2, false)) {
            assertTrue(Double.isNaN(total.doubleValue()));
        }
    }

    @Test
    void testGivenClipValueThenGradientsAreClamped() {
        var p = parameter(Tensor.of(new float[]{-3, -0.5f, 0.5f, 3}, 4), Device.CPU());
        GradClip.clipValue(List.of(p), 1);
        assertArrayEquals(new float[]{-1, -0.5f, 0.5f, 1}, p.grad().orElseThrow().floatArray());
    }

    @Test
    void testGivenPyTorchGoldenThenTheAverageMatches() {
        try (var fixtures = ParityFixtures.load("gradients"); var all = fixtures.get("ema.weights")) {
            double[] w = all.doubleArray();
            var layer = Layer.linear(4, 1);
            layer.to(Device.CPU(), smile.deep.tensor.ScalarType.Double);
            java.util.function.IntConsumer load = t -> {
                var weights = new java.util.LinkedHashMap<>(layer.weights());
                weights.put("weight", Tensor.of(java.util.Arrays.copyOfRange(w, 4 * t, 4 * t + 4), 1, 4));
                layer.loadWeights(weights, true);
            };
            load.accept(0);
            try (var ema = new ModelEma(layer, 0.9, 2)) {
                for (int t = 1; t < 6; t++) {
                    load.accept(t);
                    ema.update(layer);
                }
                assertEquals(5, ema.updates());
                var state = ema.state();
                try (var flat = state.get("weight").reshape(4)) {
                    fixtures.assertClose("ema.average", flat, ParityFixtures.Kind.ELEMENTWISE);
                }
            }
        }
    }

    @Test
    void testGivenBatchNormThenBuffersAreAveragedAndApplyRestores() {
        var net = new SequentialBlock(Layer.linear(2, 2), Layer.batchNorm1d(2));
        try (var ema = new ModelEma(net, 0.5, 0)) {
            var before = net.namedBuffers();
            var mean = before.get("1.running_mean").floatArray();
            try (var x = Tensor.of(new float[]{1, 2, 3, 4, 5, 7}, 3, 2); var out = net.apply(x)) {
                assertNotNull(out);   // a forward pass in training mode moves the batch statistics
            }
            var moved = net.namedBuffers().get("1.running_mean").floatArray();
            assertFalse(java.util.Arrays.equals(mean, moved));
            ema.update(net);

            ema.apply(net);
            var applied = net.namedBuffers().get("1.running_mean").floatArray();
            assertEquals((mean[0] + moved[0]) / 2, applied[0], 1E-6);
            // counters are not averaged
            assertEquals(1, net.namedBuffers().get("1.num_batches_tracked").to(Device.CPU()).longArray()[0]);
            assertThrows(IllegalStateException.class, () -> ema.apply(net));
            assertThrows(IllegalStateException.class, () -> ema.update(net));
            ema.restore(net);
            assertArrayEquals(moved, net.namedBuffers().get("1.running_mean").floatArray());

            var state = ema.state();
            try (var other = new ModelEma(net, 0.5, 0)) {
                other.loadState(state, ema.updates());
                assertEquals(1, other.updates());
                assertArrayEquals(state.get("0.weight").floatArray(), other.state().get("0.weight").floatArray());
            }
            assertThrows(IllegalArgumentException.class, () -> ema.update(Layer.linear(2, 2)));
        }
    }
}
