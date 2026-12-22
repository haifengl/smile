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

import org.junit.jupiter.api.Test;
import smile.deep.Torch;
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, parallel-vs-sequential parity, long-sequence numerical stability,
 * streaming {@code L == 1} fast-path, autograd convergence, and scope hygiene
 * tests for {@link MinGRULayer}.
 */
public class MinGRULayerTest {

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
        try (Tensor c = t.copy()) {
            return c.floatArray();
        }
    }

    private static double[] toDoubleArray(Tensor t) {
        try (Tensor c = t.copy()) {
            return c.doubleArray();
        }
    }

    private static void assertClose(float[] expected, float[] actual, float tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    private static void assertClose(double[] expected, double[] actual, double tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    private static double sigmoid(double x) {
        return 1.0 / (1.0 + Math.exp(-x));
    }

    private static double g(double u) {
        return u >= 0.0 ? u + 0.5 : sigmoid(u);
    }

    /**
     * Pure-Java double-precision sequential MinGRU reference for a single
     * unidirectional layer (batch-first [N, L, H_in]).
     */
    private static double[][] referenceMinGru(
            double[] x, double[] h0, double[] wProj, double[] bProj,
            int N, int L, int Hin, int H) {
        double[] out = new double[N * L * H];
        double[] hn = new double[N * H];

        for (int n = 0; n < N; n++) {
            double[] h = new double[H];
            if (h0 != null) {
                System.arraycopy(h0, n * H, h, 0, H);
            }
            for (int t = 0; t < L; t++) {
                for (int j = 0; j < H; j++) {
                    double k = bProj != null ? bProj[j] : 0.0;
                    double tx = bProj != null ? bProj[H + j] : 0.0;
                    for (int i = 0; i < Hin; i++) {
                        double xv = x[(n * L + t) * Hin + i];
                        k += wProj[j * Hin + i] * xv;
                        tx += wProj[(H + j) * Hin + i] * xv;
                    }
                    double z = sigmoid(k);
                    h[j] = (1.0 - z) * h[j] + z * g(tx);
                    out[(n * L + t) * H + j] = h[j];
                }
            }
            System.arraycopy(h, 0, hn, n * H, H);
        }
        return new double[][]{out, hn};
    }

    // -----------------------------------------------------------------------
    // 1. Parallel log-space scan vs. sequential recurrence parity
    // -----------------------------------------------------------------------

    @Test
    public void testGivenSingleLayerMinGruWhenForwardWithVariousH0ThenMatchesSequentialReference() {
        try (var scope = scoped()) {
            int N = 2, Hin = 5, H = 6;
            MinGRULayer layer = Layer.minGru(
                    MinGRULayer.options(Hin, H).batchFirst(true).dtype(ScalarType.Double));
            double[] wProj = toDoubleArray(Native.moduleParameter(layer.module(), "proj_l0.weight"));
            double[] bProj = toDoubleArray(Native.moduleParameter(layer.module(), "proj_l0.bias"));

            for (int L : new int[]{1, 7, 64, 131}) {
                Tensor x = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), N, L, Hin);
                double[] xArr = toDoubleArray(x);

                // (a) h0 == null
                try (MinGRULayer.Output resNull = layer.forwardWithState(x)) {
                    double[][] ref = referenceMinGru(xArr, null, wProj, bProj, N, L, Hin, H);
                    assertClose(ref[0], toDoubleArray(resNull.output()), 1e-11, "h0=null out L=" + L);
                    assertClose(ref[1], toDoubleArray(resNull.hidden()), 1e-11, "h0=null hn L=" + L);
                }

                // (b) h0 == zeros (must not produce log(0)=-inf NaN!)
                Tensor h0Zeros = Tensor.zeros(new Tensor.Options().dtype(ScalarType.Double), 1, N, H)
                        .setRequireGrad(true);
                try (MinGRULayer.Output resZero = layer.forward(x, h0Zeros)) {
                    double[][] ref = referenceMinGru(xArr, new double[N * H], wProj, bProj, N, L, Hin, H);
                    assertClose(ref[0], toDoubleArray(resZero.output()), 1e-11, "h0=zeros out L=" + L);
                    assertClose(ref[1], toDoubleArray(resZero.hidden()), 1e-11, "h0=zeros hn L=" + L);
                    resZero.output().sum().backward();
                    double[] h0Grad = toDoubleArray(h0Zeros.grad().orElseThrow());
                    for (double gv : h0Grad) {
                        assertTrue(Double.isFinite(gv), "h0=zeros grad must be finite at L=" + L);
                    }
                }

                // (c) h0 with negative AND positive values
                Tensor h0Signed = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), 1, N, H)
                        .mul(2.0).setRequireGrad(true);
                try (MinGRULayer.Output resSigned = layer.forward(x, h0Signed)) {
                    double[][] ref = referenceMinGru(xArr, toDoubleArray(h0Signed), wProj, bProj, N, L, Hin, H);
                    assertClose(ref[0], toDoubleArray(resSigned.output()), 1e-11, "h0=signed out L=" + L);
                    assertClose(ref[1], toDoubleArray(resSigned.hidden()), 1e-11, "h0=signed hn L=" + L);
                    resSigned.output().sum().backward();
                    double[] h0Grad = toDoubleArray(h0Signed.grad().orElseThrow());
                    for (double gv : h0Grad) {
                        assertTrue(Double.isFinite(gv), "h0=signed grad must be finite at L=" + L);
                    }
                }
            }
        }
    }

    @Test
    public void testGivenMultiLayerExpansionMinGruWhenSteppingTokenByTokenThenMatchesParallelScan() {
        try (var scope = scoped()) {
            int N = 2, L = 19, Hin = 4, H = 6;
            MinGRULayer layer = Layer.minGru(
                    MinGRULayer.options(Hin, H)
                            .numLayers(2)
                            .expansionFactor(2.0)
                            .batchFirst(true));
            layer.eval();

            assertEquals(12, layer.expandedHiddenSize());
            assertNotNull(Native.moduleParameter(layer.module(), "proj_l0.weight"));
            assertNotNull(Native.moduleParameter(layer.module(), "out_l0.weight"));
            assertNotNull(Native.moduleParameter(layer.module(), "proj_l1.weight"));
            assertNotNull(Native.moduleParameter(layer.module(), "out_l1.weight"));

            Tensor x = Tensor.randn(N, L, Hin);
            Tensor h0 = Tensor.randn(2, N, 12); // negative & positive initial state

            // Parallel scan across all L steps
            MinGRULayer.Output full = layer.forward(x, h0);
            float[] h0Before = toFloatArray(h0);

            // Step-by-step using L == 1 fast path
            Tensor state = h0;
            Tensor[] stepOuts = new Tensor[L];
            for (int t = 0; t < L; t++) {
                Tensor xt = x.narrow(1, t, 1);
                MinGRULayer.Output step = layer.forward(xt, state);
                stepOuts[t] = step.output();
                state = step.hidden();
            }
            Tensor stepped = Tensor.cat(1, stepOuts);

            assertClose(toFloatArray(full.output()), toFloatArray(stepped), 1e-4f, "parallel vs L=1 step output");
            assertClose(toFloatArray(full.hidden()), toFloatArray(state), 1e-4f, "parallel vs L=1 step hidden");
            // Verify caller's h0 was not mutated
            assertClose(h0Before, toFloatArray(h0), 0.0f, "h0 immutability");
        }
    }

    // -----------------------------------------------------------------------
    // 2. Layouts (seq-first, 2D unbatched), bidirectional, bias=false, dropout
    // -----------------------------------------------------------------------

    @Test
    public void testGivenBidirectionalSeqFirstAnd2DWhenForwardThenShapesAndValuesMatch() {
        try (var scope = scoped()) {
            MinGRULayer bi = Layer.minGru(
                    MinGRULayer.options(4, 5).numLayers(2).bidirectional(true).bias(false));
            bi.eval();
            assertFalse(bi.isBatchFirst());
            assertTrue(bi.isBidirectional());
            assertEquals(2, bi.numDirections());
            assertFalse(bi.hasBias());
            assertNotNull(Native.moduleParameter(bi.module(), "proj_l0_reverse.weight"));
            assertNull(Native.moduleParameter(bi.module(), "proj_l0.bias"));
            assertNull(Native.moduleParameter(bi.module(), "out_l0.weight")); // expansionFactor == 1.0

            Tensor x3d = Tensor.randn(7, 3, 4); // [L=7, N=3, Hin=4]
            try (MinGRULayer.Output out3d = bi.forwardWithState(x3d)) {
                assertArrayEquals(new long[]{7, 3, 10}, out3d.output().shape());
                assertArrayEquals(new long[]{4, 3, 5}, out3d.hidden().shape());

                // 2D unbatched slice matches batch index 0
                Tensor x2d = x3d.narrow(1, 0, 1).squeeze(1); // [7, 4]
                try (MinGRULayer.Output out2d = bi.forwardWithState(x2d)) {
                    assertArrayEquals(new long[]{7, 10}, out2d.output().shape());
                    assertArrayEquals(new long[]{4, 5}, out2d.hidden().shape());
                    assertClose(toFloatArray(out3d.output().narrow(1, 0, 1).squeeze(1)),
                            toFloatArray(out2d.output()), 1e-5f, "2D vs 3D bidirectional output");
                    assertClose(toFloatArray(out3d.hidden().narrow(1, 0, 1).squeeze(1)),
                            toFloatArray(out2d.hidden()), 1e-5f, "2D vs 3D bidirectional hidden");
                }
            }

            // Bidirectional with non-null h0 and non-integer expansionFactor=1.5
            MinGRULayer biExp = Layer.minGru(
                    MinGRULayer.options(4, 6).numLayers(2).bidirectional(true)
                            .expansionFactor(1.5).dropout(0.5).batchFirst(true));
            assertEquals(9, biExp.expandedHiddenSize());
            Tensor xb = Tensor.randn(2, 8, 4);
            Tensor h0 = Tensor.randn(4, 2, 9);

            biExp.eval();
            try (MinGRULayer.Output e1 = biExp.forward(xb, h0);
                 MinGRULayer.Output e2 = biExp.forward(xb, h0)) {
                assertArrayEquals(new long[]{2, 8, 12}, e1.output().shape());
                assertArrayEquals(new long[]{4, 2, 9}, e1.hidden().shape());
                assertClose(toFloatArray(e1.output()), toFloatArray(e2.output()), 0.0f, "eval deterministic");
            }
            // Verify forward(x) matches forwardWithState(x).output()
            try (MinGRULayer.Output withState = biExp.forwardWithState(xb)) {
                Tensor onlyOut = biExp.forward(xb);
                assertClose(toFloatArray(withState.output()), toFloatArray(onlyOut), 0.0f,
                        "forward vs forwardWithState");
            }

            // Multi-layer dropout in train mode is stochastic
            biExp.train();
            float[] t1 = toFloatArray(biExp.forward(xb));
            boolean anyDiff = false;
            for (int trial = 0; trial < 5; trial++) {
                float[] t2 = toFloatArray(biExp.forward(xb));
                for (int i = 0; i < t1.length; i++) {
                    if (Math.abs(t1[i] - t2[i]) > 1e-6f) {
                        anyDiff = true;
                        break;
                    }
                }
                if (anyDiff) break;
            }
            assertTrue(anyDiff, "multi-layer MinGRU with dropout=0.5 should be stochastic in train mode");
        }
    }

    // -----------------------------------------------------------------------
    // 3. Long-sequence numerical stability (L = 2048, extreme logits +/- 20)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLongSequenceWithExtremeGateLogitsWhenForwardAndBackwardThenZeroNanOrInf() {
        try (var scope = scoped()) {
            int N = 1, L = 2048, Hin = 2, H = 4;
            MinGRULayer layer = Layer.minGru(
                    MinGRULayer.options(Hin, H).batchFirst(true));

            // Push bias of gate logits to +20 (first half) and -20 (second half)
            Tensor wProj = Native.moduleParameter(layer.module(), "proj_l0.weight");
            try (var guard = Tensor.noGradGuard()) {
                wProj.fill_(0.01);
            }
            float[] bVals = new float[2 * H];
            bVals[0] = 20.0f;
            bVals[1] = -20.0f;
            bVals[2] = 15.0f;
            bVals[3] = -15.0f;
            bVals[4] = 10.0f;
            bVals[5] = -10.0f;
            bVals[6] = 0.0f;
            bVals[7] = 5.0f;
            layer.loadStateDict(java.util.Map.of("proj_l0.bias", Tensor.of(bVals, 2 * H)), false);

            Tensor x = Tensor.randn(N, L, Hin).setRequireGrad(true);
            Tensor h0 = Tensor.randn(1, N, H).setRequireGrad(true);

            try (MinGRULayer.Output out = layer.forward(x, h0)) {
                float[] yVals = toFloatArray(out.output());
                for (int i = 0; i < yVals.length; i++) {
                    assertTrue(Float.isFinite(yVals[i]), "Non-finite output at index " + i + ": " + yVals[i]);
                }

                out.output().mean().backward();

                float[] xGrad = toFloatArray(x.grad().orElseThrow());
                for (int i = 0; i < xGrad.length; i++) {
                    assertTrue(Float.isFinite(xGrad[i]), "Non-finite x.grad at index " + i + ": " + xGrad[i]);
                }
                float[] h0Grad = toFloatArray(h0.grad().orElseThrow());
                for (int i = 0; i < h0Grad.length; i++) {
                    assertTrue(Float.isFinite(h0Grad[i]), "Non-finite h0.grad at index " + i + ": " + h0Grad[i]);
                }
                float[] wGrad = toFloatArray(wProj.grad().orElseThrow());
                for (int i = 0; i < wGrad.length; i++) {
                    assertTrue(Float.isFinite(wGrad[i]), "Non-finite wProj.grad at index " + i + ": " + wGrad[i]);
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // 4. Training convergence in SequentialBlock & AutoScope hygiene
    // -----------------------------------------------------------------------

    @Test
    public void testGivenMinGruInSequentialBlockWhenTrainedWithAdamThenLossDropsSignificantly() {
        Torch.manualSeed(42);
        try (var scope = scoped()) {
            SequentialBlock net = new SequentialBlock(
                    Layer.minGru(MinGRULayer.options(3, 12).numLayers(2).batchFirst(true)),
                    Layer.linear(12, 1)
            );
            Model model = new Model(net);
            Optimizer opt = Optimizer.adam(model.net(), 0.05).build();
            Loss mse = Loss.mse();

            // Synthetic running-average target
            int N = 8, L = 16;
            Tensor x = Tensor.randn(N, L, 3);
            Tensor target = x.mean(2, true).cumsum(1).div((double) L);

            float initialLoss = Float.NaN;
            float finalLoss = Float.NaN;
            // 150 steps: after 60, about 1 initialization in 10 had not yet halved the loss
            for (int step = 0; step < 150; step++) {
                opt.zeroGrad();
                try (Tensor pred = net.forward(x);
                     Tensor loss = mse.apply(pred, target)) {
                    float v = loss.floatValue();
                    if (step == 0) initialLoss = v;
                    finalLoss = v;
                    loss.backward();
                    opt.step();
                }
            }
            assertTrue(finalLoss < initialLoss * 0.5f,
                    "Expected >= 50% loss drop: initial=" + initialLoss + ", final=" + finalLoss);
        }
    }

    @Test
    public void testGivenAutoScopeWhenRunningMinGruRepeatedlyThenScopeDepthRestoresCleanly() {
        MinGRULayer layer = Layer.minGru(MinGRULayer.options(4, 8).batchFirst(true));
        int depthBefore = Tensor.scopeDepth();
        try (var scope = scoped()) {
            Tensor x = Tensor.randn(2, 16, 4);
            for (int i = 0; i < 30; i++) {
                try (MinGRULayer.Output out = layer.forwardWithState(x)) {
                    assertArrayEquals(new long[]{2, 16, 8}, out.output().shape());
                }
            }
        }
        assertEquals(depthBefore, Tensor.scopeDepth());
    }

    // -----------------------------------------------------------------------
    // 5. Validation & error paths
    // -----------------------------------------------------------------------

    @Test
    public void testGivenInvalidOptionsOrInputsWhenConstructedOrCalledThenThrowsCleanly() {
        assertThrows(IllegalArgumentException.class, () -> Layer.minGru(0, 4));
        assertThrows(IllegalArgumentException.class, () -> Layer.minGru(4, 0));
        assertThrows(IllegalArgumentException.class, () -> Layer.minGru(4, 4, 0));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.minGru(MinGRULayer.options(4, 4).dropout(-0.1)));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.minGru(MinGRULayer.options(4, 4).dropout(Double.NaN)));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.minGru(MinGRULayer.options(4, 4).expansionFactor(0.5)));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.minGru(MinGRULayer.options(4, 4).expansionFactor(Double.POSITIVE_INFINITY)));

        try (var scope = scoped()) {
            MinGRULayer layer = Layer.minGru(MinGRULayer.options(4, 6).batchFirst(true));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(4)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(2, 5, 3)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.zeros(2, 0, 4)));
            // Wrong h0 rank/shape
            assertThrows(IllegalArgumentException.class,
                    () -> layer.forward(Tensor.randn(2, 5, 4), Tensor.randn(1, 6)));
            assertThrows(IllegalArgumentException.class,
                    () -> layer.forward(Tensor.randn(2, 5, 4), Tensor.randn(2, 2, 6)));
        }
    }
}
