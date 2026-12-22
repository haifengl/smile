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
package smile.deep.layer;

import java.util.Map;
import org.junit.jupiter.api.Test;
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, numerical parity, multi-dim normalization, autograd, and lifecycle
 * tests for {@link LayerNormLayer}.
 */
public class LayerNormLayerTest {

    @FunctionalInterface
    private interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static Scope scoped() {
        Tensor.push(new AutoScope());
        return Tensor::pop;
    }

    private static float[] toFloatArray(Tensor t) {
        try (Tensor c = t.contiguous();
             Tensor owned = c.copy()) {
            return owned.floatArray();
        }
    }

    private static double[] referenceLayerNorm(float[] x, int outer, int normSize,
                                               float[] weight, float[] bias, double eps) {
        double[] y = new double[outer * normSize];
        for (int o = 0; o < outer; o++) {
            int base = o * normSize;
            double mean = 0.0;
            for (int i = 0; i < normSize; i++) mean += x[base + i];
            mean /= normSize;

            double var = 0.0;
            for (int i = 0; i < normSize; i++) {
                double d = x[base + i] - mean;
                var += d * d;
            }
            var /= normSize;
            double invStd = 1.0 / Math.sqrt(var + eps);

            for (int i = 0; i < normSize; i++) {
                double v = (x[base + i] - mean) * invStd;
                if (weight != null) v *= weight[i];
                if (bias != null) v += bias[i];
                y[base + i] = v;
            }
        }
        return y;
    }

    private static void assertClose(double[] expected, float[] actual, double tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    @Test
    public void testGivenLastDimLayerNormWhenForwardThenMatchesReferenceFor2DAnd3DInputs() {
        try (var scope = scoped();
             var ln = Layer.layerNorm(6, 1e-4)) {
            assertArrayEquals(new long[]{6}, ln.normalizedShape());
            assertEquals(1e-4, ln.eps(), 1e-12);
            assertTrue(ln.isElementwiseAffine());
            assertArrayEquals(new long[]{6}, ln.weight().shape());
            assertArrayEquals(new long[]{6}, ln.bias().shape());

            // Non-trivial weight and bias via loadStateDict
            Tensor w = Tensor.of(new float[]{1.5f, 0.5f, 2.0f, -1.0f, 0.75f, 1.25f}, 6);
            Tensor b = Tensor.of(new float[]{0.1f, -0.2f, 0.3f, 0.0f, 0.5f, -0.4f}, 6);
            ln.loadStateDict(Map.of("weight", w, "bias", b), true);

            // 3D sequence [N=2, L=4, D=6]
            Tensor x3d = Tensor.randn(2, 4, 6);
            Tensor y3d = ln.forward(x3d);
            assertArrayEquals(new long[]{2, 4, 6}, y3d.shape());
            double[] ref3d = referenceLayerNorm(toFloatArray(x3d), 8, 6,
                    toFloatArray(w), toFloatArray(b), 1e-4);
            assertClose(ref3d, toFloatArray(y3d), 1e-5, "3D LayerNorm");

            // 2D input [N=5, D=6]
            Tensor x2d = Tensor.randn(5, 6);
            Tensor y2d = ln.forward(x2d);
            assertArrayEquals(new long[]{5, 6}, y2d.shape());
            double[] ref2d = referenceLayerNorm(toFloatArray(x2d), 5, 6,
                    toFloatArray(w), toFloatArray(b), 1e-4);
            assertClose(ref2d, toFloatArray(y2d), 1e-5, "2D LayerNorm");
        }
    }

    @Test
    public void testGivenMultiDimAndNoAffineLayerNormWhenForwardThenMatchesReference() {
        try (var scope = scoped();
             var ln = Layer.layerNorm(new long[]{3, 4}, 1e-5, false)) {
            assertArrayEquals(new long[]{3, 4}, ln.normalizedShape());
            assertFalse(ln.isElementwiseAffine());
            assertNull(ln.weight());
            assertNull(ln.bias());

            // Defensive copy check on normalizedShape()
            long[] shapeCopy = ln.normalizedShape();
            shapeCopy[0] = 999;
            assertArrayEquals(new long[]{3, 4}, ln.normalizedShape());

            Tensor x = Tensor.randn(2, 3, 4);
            Tensor y = ln.forward(x);
            assertArrayEquals(new long[]{2, 3, 4}, y.shape());
            double[] ref = referenceLayerNorm(toFloatArray(x), 2, 12, null, null, 1e-5);
            assertClose(ref, toFloatArray(y), 1e-5, "multi-dim no-affine LayerNorm");
        }
    }

    @Test
    public void testGivenLayerNormInSequentialBlockWhenTrainedWithAdamThenGradsFlowAndLossDrops() {
        try (var scope = scoped();
             var ln = Layer.layerNorm(5)) {
            SequentialBlock net = new SequentialBlock(ln);
            Tensor x = Tensor.randn(4, 3, 5).setRequireGrad(true);
            Tensor target = Tensor.full(2.0, 4, 3, 5);

            Tensor y0 = net.forward(x);
            Tensor loss0 = Loss.mse().apply(y0, target);
            float initialLoss = loss0.floatValue();
            loss0.backward();
            assertTrue(x.grad().isPresent());
            assertTrue(ln.weight().grad().isPresent());
            assertTrue(ln.bias().grad().isPresent());

            Optimizer opt = Optimizer.adam(net, 0.1).build();
            float finalLoss = initialLoss;
            for (int i = 0; i < 40; i++) {
                opt.zeroGrad();
                Tensor loss = Loss.mse().apply(net.forward(x.detach()), target);
                finalLoss = loss.floatValue();
                loss.backward();
                opt.step();
            }
            assertTrue(finalLoss < initialLoss * 0.25f, "LayerNorm loss should decrease");
        }
    }

    @Test
    public void testGivenInvalidConfigOrClosedLayerWhenCalledThenThrowsCleanly() {
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(0));
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(-3));
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(new long[]{}, 1e-5, true));
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(new long[]{4, 0}, 1e-5, true));
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(4, -1e-5));
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(4, Double.NaN));
        assertThrows(IllegalArgumentException.class, () -> new LayerNormLayer(4, Double.POSITIVE_INFINITY));
        assertThrows(NullPointerException.class, () -> new LayerNormLayer((long[]) null, 1e-5, true));

        try (var scope = scoped();
             var ln = new LayerNormLayer(new long[]{3, 4}, 1e-5, true)) {
            assertThrows(RuntimeException.class, () -> ln.forward(Tensor.randn(2, 3, 5)));
            assertThrows(RuntimeException.class, () -> ln.forward(Tensor.randn(4)));
        }

        LayerNormLayer closed = new LayerNormLayer(4);
        closed.close();
        try (var scope = scoped()) {
            assertThrows(IllegalStateException.class, () -> closed.forward(Tensor.randn(2, 4)));
        }
    }
}
