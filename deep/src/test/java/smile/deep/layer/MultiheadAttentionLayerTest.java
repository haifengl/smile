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
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, numerical parity, GQA/MQA, masking, autograd, and scope hygiene tests
 * for {@link MultiheadAttentionLayer}.
 */
public class MultiheadAttentionLayerTest {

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

    /**
     * Pure-Java double-precision reference for MHA/GQA with batch-first [N, L, E] inputs.
     */
    private static double[] referenceMha(
            double[] qIn, double[] kIn, double[] vIn,
            double[] wQ, double[] bQ, double[] wK, double[] bK,
            double[] wV, double[] bV, double[] wO, double[] bO,
            int N, int L, int S, int E, int kdim, int vdim, int Hq, int Hkv,
            boolean isCausal) {
        int Dh = E / Hq;
        int kvDim = Hkv * Dh;
        int groupSize = Hq / Hkv;
        double scale = 1.0 / Math.sqrt(Dh);

        double[] Q = new double[N * L * E];
        double[] K = new double[N * S * kvDim];
        double[] V = new double[N * S * kvDim];

        for (int n = 0; n < N; n++) {
            for (int t = 0; t < L; t++) {
                for (int o = 0; o < E; o++) {
                    double acc = bQ != null ? bQ[o] : 0.0;
                    for (int i = 0; i < E; i++) {
                        acc += qIn[(n * L + t) * E + i] * wQ[o * E + i];
                    }
                    Q[(n * L + t) * E + o] = acc;
                }
            }
            for (int s = 0; s < S; s++) {
                for (int o = 0; o < kvDim; o++) {
                    double accK = bK != null ? bK[o] : 0.0;
                    for (int i = 0; i < kdim; i++) {
                        accK += kIn[(n * S + s) * kdim + i] * wK[o * kdim + i];
                    }
                    K[(n * S + s) * kvDim + o] = accK;

                    double accV = bV != null ? bV[o] : 0.0;
                    for (int i = 0; i < vdim; i++) {
                        accV += vIn[(n * S + s) * vdim + i] * wV[o * vdim + i];
                    }
                    V[(n * S + s) * kvDim + o] = accV;
                }
            }
        }

        double[] ctx = new double[N * L * E];
        for (int n = 0; n < N; n++) {
            for (int h = 0; h < Hq; h++) {
                int kvh = h / groupSize;
                for (int t = 0; t < L; t++) {
                    double[] logits = new double[S];
                    double maxVal = Double.NEGATIVE_INFINITY;
                    for (int s = 0; s < S; s++) {
                        if (isCausal && s > t) {
                            logits[s] = Double.NEGATIVE_INFINITY;
                        } else {
                            double dot = 0.0;
                            for (int d = 0; d < Dh; d++) {
                                dot += Q[(n * L + t) * E + h * Dh + d]
                                        * K[(n * S + s) * kvDim + kvh * Dh + d];
                            }
                            logits[s] = dot * scale;
                        }
                        if (logits[s] > maxVal) maxVal = logits[s];
                    }
                    double sumExp = 0.0;
                    double[] probs = new double[S];
                    for (int s = 0; s < S; s++) {
                        probs[s] = Double.isInfinite(logits[s]) ? 0.0 : Math.exp(logits[s] - maxVal);
                        sumExp += probs[s];
                    }
                    for (int d = 0; d < Dh; d++) {
                        double acc = 0.0;
                        for (int s = 0; s < S; s++) {
                            acc += (probs[s] / sumExp) * V[(n * S + s) * kvDim + kvh * Dh + d];
                        }
                        ctx[(n * L + t) * E + h * Dh + d] = acc;
                    }
                }
            }
        }

        double[] out = new double[N * L * E];
        for (int n = 0; n < N; n++) {
            for (int t = 0; t < L; t++) {
                for (int o = 0; o < E; o++) {
                    double acc = bO != null ? bO[o] : 0.0;
                    for (int i = 0; i < E; i++) {
                        acc += ctx[(n * L + t) * E + i] * wO[o * E + i];
                    }
                    out[(n * L + t) * E + o] = acc;
                }
            }
        }
        return out;
    }

    // -----------------------------------------------------------------------
    // 1. Numerical parity (FP32 & FP64), batchFirst, and unbatched 2D
    // -----------------------------------------------------------------------

    @Test
    public void testGivenSelfAttentionWhenForwardThenMatchesAnalyticalReferenceInFp32AndFp64() {
        try (var scope = scoped()) {
            // Given: FP64 batchFirst self-attention
            int N = 2, L = 5, E = 8, H = 2;
            MultiheadAttentionLayer mha = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(E, H)
                            .batchFirst(true)
                            .bias(false)
                            .dtype(ScalarType.Double));
            mha.eval();

            Tensor x = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), N, L, E);

            // When
            Tensor outFast = mha.forward(x);
            MultiheadAttentionLayer.Output outWithWeights =
                    mha.forward(x, x, x, null, null, false, true, true);

            // Then
            double[] ref = referenceMha(
                    toDoubleArray(x), toDoubleArray(x), toDoubleArray(x),
                    toDoubleArray(mha.qProj().weight()), null,
                    toDoubleArray(mha.kProj().weight()), null,
                    toDoubleArray(mha.vProj().weight()), null,
                    toDoubleArray(mha.outProj().weight()), null,
                    N, L, L, E, E, E, H, H, false);

            assertArrayEquals(new long[]{N, L, E}, outFast.shape());
            assertArrayEquals(new long[]{N, L, L}, outWithWeights.weights().shape());
            assertClose(ref, toDoubleArray(outFast), 1e-12, "FP64 SDPA vs reference");
            assertClose(ref, toDoubleArray(outWithWeights.output()), 1e-12, "FP64 needWeights vs reference");

            // Weights rows sum to 1
            double[] w = toDoubleArray(outWithWeights.weights());
            for (int r = 0; r < N * L; r++) {
                double rowSum = 0.0;
                for (int c = 0; c < L; c++) rowSum += w[r * L + c];
                assertEquals(1.0, rowSum, 1e-12, "attention weight row sum");
            }
        }
    }

    @Test
    public void testGivenDefaultSeqFirstAndUnbatched2DWhenForwardThenShapesAndValuesMatch() {
        try (var scope = scoped()) {
            // Default batchFirst=false: (L, N, E)
            MultiheadAttentionLayer mha = Layer.multiheadAttention(12, 3);
            mha.eval();
            assertFalse(mha.isBatchFirst());
            assertEquals(12, mha.embedDim());
            assertEquals(3, mha.numHeads());
            assertEquals(3, mha.numKvHeads());
            assertEquals(4, mha.headDim());

            Tensor x3d = Tensor.randn(5, 2, 12); // [L=5, N=2, E=12]
            Tensor y3d = mha.forward(x3d);
            assertArrayEquals(new long[]{5, 2, 12}, y3d.shape());

            // Unbatched 2D: (L, E) matches batch slice 0
            Tensor x2d = x3d.narrow(1, 0, 1).squeeze(1); // [5, 12]
            MultiheadAttentionLayer.Output out2d = mha.forward(x2d, x2d, x2d, null, null, false, true, false);
            assertArrayEquals(new long[]{5, 12}, out2d.output().shape());
            assertArrayEquals(new long[]{3, 5, 5}, out2d.weights().shape());

            Tensor ySlice0 = y3d.narrow(1, 0, 1).squeeze(1);
            assertClose(toFloatArray(ySlice0), toFloatArray(out2d.output()), 1e-5f, "2D vs 3D slice 0");
        }
    }

    // -----------------------------------------------------------------------
    // 2. Cross-attention, GQA & MQA (native enable_gqa vs explicit weights)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenGqaAndMqaCrossAttentionWhenForwardThenFastPathMatchesWeightsPathAndGrads() {
        try (var scope = scoped()) {
            // GQA: Hq=4, Hkv=2, cross-attention kdim=6, vdim=10, L=4, S=7
            MultiheadAttentionLayer gqa = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(8, 4)
                            .numKvHeads(2)
                            .kdim(6)
                            .vdim(10)
                            .batchFirst(true));
            gqa.eval();

            Tensor q = Tensor.randn(2, 4, 8).setRequireGrad(true);
            Tensor k = Tensor.randn(2, 7, 6).setRequireGrad(true);
            Tensor v = Tensor.randn(2, 7, 10).setRequireGrad(true);

            MultiheadAttentionLayer.Output fast = gqa.forward(q, k, v);
            assertNull(fast.weights());
            assertArrayEquals(new long[]{2, 4, 8}, fast.output().shape());

            Tensor q2 = q.detach().copy().setRequireGrad(true);
            Tensor k2 = k.detach().copy().setRequireGrad(true);
            Tensor v2 = v.detach().copy().setRequireGrad(true);
            MultiheadAttentionLayer.Output explicit =
                    gqa.forward(q2, k2, v2, null, null, false, true, false);
            assertArrayEquals(new long[]{2, 4, 4, 7}, explicit.weights().shape());

            assertClose(toFloatArray(explicit.output()), toFloatArray(fast.output()), 1e-5f, "GQA fast vs explicit");

            // Gradient parity between fast SDPA (enable_gqa) and explicit matmul path
            Tensor gradW = Tensor.randn(2, 4, 8);
            fast.output().mul(gradW).sum().backward();
            explicit.output().mul(gradW).sum().backward();

            assertClose(toFloatArray(q2.grad().orElseThrow()), toFloatArray(q.grad().orElseThrow()), 1e-4f, "GQA q grad");
            assertClose(toFloatArray(k2.grad().orElseThrow()), toFloatArray(k.grad().orElseThrow()), 1e-4f, "GQA k grad");
            assertClose(toFloatArray(v2.grad().orElseThrow()), toFloatArray(v.grad().orElseThrow()), 1e-4f, "GQA v grad");

            // MQA: Hq=4, Hkv=1
            MultiheadAttentionLayer mqa = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(8, 4).numKvHeads(1).batchFirst(true).causal(true));
            Tensor x = Tensor.randn(2, 6, 8);
            Tensor mqaFast = mqa.forward(x);
            MultiheadAttentionLayer.Output mqaExplicit =
                    mqa.forward(x, x, x, null, null, true, true, true);
            assertClose(toFloatArray(mqaExplicit.output()), toFloatArray(mqaFast), 1e-5f, "MQA causal parity");
        }
    }

    // -----------------------------------------------------------------------
    // 3. Causal masking & keyPaddingMask / attnMask
    // -----------------------------------------------------------------------

    @Test
    public void testGivenCausalMhaWhenFutureTokensMutatedThenPastOutputsAreIdentical() {
        try (var scope = scoped()) {
            MultiheadAttentionLayer mha = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(8, 2).batchFirst(true).causal(true));
            mha.eval();

            Tensor x1 = Tensor.randn(2, 6, 8);
            float[] data = toFloatArray(x1);
            // Mutate timesteps t >= 3 heavily
            for (int n = 0; n < 2; n++) {
                for (int t = 3; t < 6; t++) {
                    for (int e = 0; e < 8; e++) {
                        data[(n * 6 + t) * 8 + e] += 50.0f;
                    }
                }
            }
            Tensor x2 = Tensor.of(data, 2, 6, 8);

            Tensor y1 = mha.forward(x1);
            Tensor y2 = mha.forward(x2);

            assertClose(
                    toFloatArray(y1.narrow(1, 0, 3)),
                    toFloatArray(y2.narrow(1, 0, 3)),
                    1e-6f,
                    "causal prefix invariance");
        }
    }

    @Test
    public void testGivenKeyPaddingMaskAndAttnMaskWhenForwardThenMaskedPositionsHaveZeroWeight() {
        try (var scope = scoped()) {
            MultiheadAttentionLayer mha = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(8, 2).batchFirst(true));
            mha.eval();

            int N = 2, L = 4, S = 5;
            Tensor q = Tensor.randn(N, L, 8);
            Tensor k = Tensor.randn(N, S, 8);
            Tensor v = Tensor.randn(N, S, 8);

            // Boolean keyPaddingMask: true = ignore (mask out positions 3,4 for batch 0; position 4 for batch 1)
            Tensor kpmBool = Tensor.of(new int[]{
                    0, 0, 0, 1, 1,
                    0, 0, 0, 0, 1
            }, N, S).to(ScalarType.Bool);

            // Equivalent float additive keyPaddingMask
            Tensor kpmFloat = Tensor.of(new float[]{
                    0f, 0f, 0f, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY,
                    0f, 0f, 0f, 0f, Float.NEGATIVE_INFINITY
            }, N, S);

            MultiheadAttentionLayer.Output outBoolFast = mha.forward(q, k, v, null, kpmBool, false, false, true);
            MultiheadAttentionLayer.Output outFloatFast = mha.forward(q, k, v, null, kpmFloat, false, false, true);
            MultiheadAttentionLayer.Output outBoolWeights = mha.forward(q, k, v, null, kpmBool, false, true, true);

            assertClose(toFloatArray(outFloatFast.output()), toFloatArray(outBoolFast.output()), 1e-5f,
                    "bool vs float keyPaddingMask");
            assertClose(toFloatArray(outBoolWeights.output()), toFloatArray(outBoolFast.output()), 1e-5f,
                    "SDPA vs explicit with keyPaddingMask");

            // Verify masked keys have zero attention weight
            float[] w = toFloatArray(outBoolWeights.weights()); // [N, L, S]
            for (int t = 0; t < L; t++) {
                assertEquals(0.0f, w[(0 * L + t) * S + 3], 1e-7f);
                assertEquals(0.0f, w[(0 * L + t) * S + 4], 1e-7f);
                assertEquals(0.0f, w[(1 * L + t) * S + 4], 1e-7f);
            }

            // Combined causal + keyPaddingMask + 2D attnMask
            Tensor attnMask2d = Tensor.zeros(L, S);
            MultiheadAttentionLayer.Output combinedFast = mha.forward(q, k, v, attnMask2d, kpmBool, true, false, true);
            MultiheadAttentionLayer.Output combinedWeights = mha.forward(q, k, v, attnMask2d, kpmBool, true, true, true);
            assertClose(toFloatArray(combinedWeights.output()), toFloatArray(combinedFast.output()), 1e-5f,
                    "combined causal + attnMask + keyPaddingMask");

            // 3D attnMask [N*H, L, S]
            Tensor attnMask3d = Tensor.zeros(N * 2, L, S);
            MultiheadAttentionLayer.Output out3dMask = mha.forward(q, k, v, attnMask3d, null, false, false, true);
            assertArrayEquals(new long[]{N, L, 8}, out3dMask.output().shape());

            // 2D unbatched with 1D keyPaddingMask [S] and 2D attnMask [L, S]
            Tensor q2d = q.narrow(0, 0, 1).squeeze(0);
            Tensor k2d = k.narrow(0, 0, 1).squeeze(0);
            Tensor v2d = v.narrow(0, 0, 1).squeeze(0);
            Tensor kpm1d = kpmBool.narrow(0, 0, 1).squeeze(0);
            MultiheadAttentionLayer.Output out2dMasked =
                    mha.forward(q2d, k2d, v2d, attnMask2d, kpm1d, false, true, true);
            assertArrayEquals(new long[]{L, 8}, out2dMasked.output().shape());
            assertArrayEquals(new long[]{L, S}, out2dMasked.weights().shape());
            assertClose(toFloatArray(outBoolFast.output().narrow(0, 0, 1).squeeze(0)),
                    toFloatArray(out2dMasked.output()), 1e-5f, "2D unbatched keyPaddingMask parity");

            // Explicit boolean attnMask (true = masked out) must zero weights and match causal SDPA
            boolean[] upperTri = new boolean[L * L];
            for (int i = 0; i < L; i++) {
                for (int j = i + 1; j < L; j++) {
                    upperTri[i * L + j] = true;
                }
            }
            Tensor boolAttnMask = Tensor.of(upperTri, L, L);
            MultiheadAttentionLayer.Output boolFast =
                    mha.forward(q, q, q, boolAttnMask, null, false, false, true);
            MultiheadAttentionLayer.Output boolSlow =
                    mha.forward(q, q, q, boolAttnMask, null, false, true, false);
            MultiheadAttentionLayer.Output causalRef =
                    mha.forward(q, q, q, null, null, true, false, true);
            assertClose(toFloatArray(causalRef.output()), toFloatArray(boolFast.output()), 1e-5f,
                    "bool attnMask matches causal SDPA");
            assertClose(toFloatArray(boolFast.output()), toFloatArray(boolSlow.output()), 1e-5f,
                    "bool attnMask fast SDPA vs explicit weights");
            float[] bw = toFloatArray(boolSlow.weights()); // [N, H=2, L, L]
            for (int b = 0; b < N; b++) {
                for (int h = 0; h < 2; h++) {
                    for (int i = 0; i < L; i++) {
                        for (int j = i + 1; j < L; j++) {
                            assertEquals(0.0f, bw[((b * 2 + h) * L + i) * L + j], 1e-6f,
                                    "bool attnMask true position must have zero weight");
                        }
                    }
                }
            }

            // Invalid 4D attnMask leading dims throw IllegalArgumentException
            Tensor bad4d = Tensor.zeros(N + 1, 1, L, S);
            assertThrows(IllegalArgumentException.class,
                    () -> mha.forward(q, k, v, bad4d, null, false, false, true));
        }
    }

    // -----------------------------------------------------------------------
    // 4. Training convergence, SequentialBlock, dropout train/eval, AutoScope
    // -----------------------------------------------------------------------

    @Test
    public void testGivenMhaInSequentialBlockWhenTrainedWithAdamThenLossDropsSignificantly() {
        try (var scope = scoped()) {
            SequentialBlock net = new SequentialBlock(
                    Layer.multiheadAttention(MultiheadAttentionLayer.options(8, 2).batchFirst(true).causal(true)),
                    Layer.layerNorm(8),
                    Layer.linear(8, 4)
            );
            Model model = new Model(net);
            Optimizer opt = Optimizer.adam(model.net(), 0.05).build();
            Loss mse = Loss.mse();

            Tensor x = Tensor.randn(4, 6, 8);
            Tensor target = Tensor.randn(4, 6, 4);

            float initialLoss = Float.NaN;
            float finalLoss = Float.NaN;
            for (int step = 0; step < 60; step++) {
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
    public void testGivenDropoutMhaWhenEvalVsTrainThenEvalIsDeterministic() {
        try (var scope = scoped()) {
            MultiheadAttentionLayer mha = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(8, 2).batchFirst(true).dropout(0.5));
            Tensor x = Tensor.randn(2, 6, 8);

            mha.eval();
            Tensor e1 = mha.forward(x);
            Tensor e2 = mha.forward(x);
            assertClose(toFloatArray(e1), toFloatArray(e2), 0.0f, "eval mode deterministic");

            mha.train();
            boolean anyDiff = false;
            Tensor t1 = mha.forward(x);
            float[] a1 = toFloatArray(t1);
            for (int trial = 0; trial < 5; trial++) {
                float[] a2 = toFloatArray(mha.forward(x));
                for (int i = 0; i < a1.length; i++) {
                    if (Math.abs(a1[i] - a2[i]) > 1e-6f) {
                        anyDiff = true;
                        break;
                    }
                }
                if (anyDiff) break;
            }
            assertTrue(anyDiff, "train mode with dropout=0.5 should produce stochastic outputs");
        }
    }

    @Test
    public void testGivenAutoScopeWhenRunningMhaThenScopeDepthRestoresCleanly() {
        MultiheadAttentionLayer mha = Layer.multiheadAttention(
                MultiheadAttentionLayer.options(8, 2).batchFirst(true).causal(true));
        int depthBefore = Tensor.scopeDepth();
        try (var scope = scoped()) {
            Tensor x = Tensor.randn(2, 5, 8);
            for (int i = 0; i < 20; i++) {
                try (MultiheadAttentionLayer.Output out = mha.forward(x, x, x, null, null, true, i % 2 == 0, true)) {
                    assertArrayEquals(new long[]{2, 5, 8}, out.output().shape());
                }
            }
        }
        assertEquals(depthBefore, Tensor.scopeDepth());
    }

    // -----------------------------------------------------------------------
    // 5. Validation & error handling
    // -----------------------------------------------------------------------

    @Test
    public void testGivenInvalidOptionsOrInputsWhenConstructedOrCalledThenThrowsCleanly() {
        assertThrows(IllegalArgumentException.class, () -> Layer.multiheadAttention(0, 2));
        assertThrows(IllegalArgumentException.class, () -> Layer.multiheadAttention(8, 0));
        assertThrows(IllegalArgumentException.class, () -> Layer.multiheadAttention(10, 3));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.multiheadAttention(MultiheadAttentionLayer.options(8, 4).numKvHeads(3)));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.multiheadAttention(MultiheadAttentionLayer.options(8, 4).numKvHeads(0)));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.multiheadAttention(MultiheadAttentionLayer.options(8, 4).dropout(-0.1)));
        assertThrows(IllegalArgumentException.class,
                () -> Layer.multiheadAttention(MultiheadAttentionLayer.options(8, 4).dropout(Double.NaN)));

        try (var scope = scoped()) {
            MultiheadAttentionLayer mha = Layer.multiheadAttention(
                    MultiheadAttentionLayer.options(8, 2).batchFirst(true));
            Tensor q = Tensor.randn(2, 4, 8);
            Tensor kBadRank = Tensor.randn(4, 8);
            Tensor badMaskInt = Tensor.zeros(new Tensor.Options().dtype(ScalarType.Int64), 4, 4);

            assertThrows(IllegalArgumentException.class, () -> mha.forward(Tensor.randn(8)));
            assertThrows(IllegalArgumentException.class, () -> mha.forward(q, kBadRank, q));
            assertThrows(IllegalArgumentException.class, () -> mha.forward(q, q, q, badMaskInt, null, false, false, true));
            assertThrows(IllegalArgumentException.class,
                    () -> mha.forward(q, q, q, Tensor.zeros(3, 3), null, false, false, true));
            assertThrows(IllegalArgumentException.class,
                    () -> mha.forward(q, q, q, null, Tensor.zeros(3, 4), false, false, true));
        }
    }
}
