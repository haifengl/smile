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

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.CUDA;
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Device;
import smile.deep.tensor.Index;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, numerical parity, autograd, serialization, scope hygiene, and CUDA
 * tests for {@link GRULayer}.
 */
public class GRULayerTest {

    // -----------------------------------------------------------------------
    // Reference pure-Java PyTorch GRU equations (double precision)
    // -----------------------------------------------------------------------

    private static double sigmoid(double x) {
        return 1.0 / (1.0 + Math.exp(-x));
    }

    /**
     * Pure-Java reference implementation of a single-layer unidirectional
     * PyTorch GRU matching {@code torch.nn.GRU} gate equations:
     * <pre>
     * r_t = sigmoid(W_ir x_t + b_ir + W_hr h_(t-1) + b_hr)
     * z_t = sigmoid(W_iz x_t + b_iz + W_hz h_(t-1) + b_hz)
     * n_t = tanh(W_in x_t + b_in + r_t * (W_hn h_(t-1) + b_hn))
     * h_t = (1 - z_t) * n_t + z_t * h_(t-1)
     * </pre>
     * Layout: {@code x} is {@code [L][N][H_in]}, {@code h0} is {@code [N][H_out]},
     * returns {@code output[L][N][H_out]}.
     */
    private static double[][][] referenceGru(
            double[][][] x,
            double[][] h0,
            double[][] wIh, // [3*H, H_in]
            double[][] wHh, // [3*H, H]
            double[] bIh,   // [3*H] or null
            double[] bHh    // [3*H] or null
    ) {
        int L = x.length;
        int N = x[0].length;
        int Hin = x[0][0].length;
        int H = wHh[0].length;
        double[][][] out = new double[L][N][H];
        double[][] hPrev = new double[N][H];
        for (int n = 0; n < N; n++) {
            System.arraycopy(h0[n], 0, hPrev[n], 0, H);
        }

        for (int t = 0; t < L; t++) {
            double[][] hCur = new double[N][H];
            for (int n = 0; n < N; n++) {
                double[] gi = new double[3 * H];
                double[] gh = new double[3 * H];
                for (int r = 0; r < 3 * H; r++) {
                    double si = bIh != null ? bIh[r] : 0.0;
                    for (int c = 0; c < Hin; c++) {
                        si += wIh[r][c] * x[t][n][c];
                    }
                    gi[r] = si;

                    double sh = bHh != null ? bHh[r] : 0.0;
                    for (int c = 0; c < H; c++) {
                        sh += wHh[r][c] * hPrev[n][c];
                    }
                    gh[r] = sh;
                }
                for (int j = 0; j < H; j++) {
                    double rGate = sigmoid(gi[j] + gh[j]);
                    double zGate = sigmoid(gi[H + j] + gh[H + j]);
                    // PyTorch ordering: r_t * (W_hn h_(t-1) + b_hn)
                    double nGate = Math.tanh(gi[2 * H + j] + rGate * gh[2 * H + j]);
                    hCur[n][j] = (1.0 - zGate) * nGate + zGate * hPrev[n][j];
                    out[t][n][j] = hCur[n][j];
                }
            }
            hPrev = hCur;
        }
        return out;
    }

    private static float[] flatten2d(double[][] a) {
        int rows = a.length;
        int cols = a[0].length;
        float[] flat = new float[rows * cols];
        for (int i = 0; i < rows; i++) {
            for (int j = 0; j < cols; j++) {
                flat[i * cols + j] = (float) a[i][j];
            }
        }
        return flat;
    }

    private static float[] flatten1d(double[] a) {
        float[] flat = new float[a.length];
        for (int i = 0; i < a.length; i++) {
            flat[i] = (float) a[i];
        }
        return flat;
    }

    private static float[] flatten3d(double[][][] a) {
        int d0 = a.length;
        int d1 = a[0].length;
        int d2 = a[0][0].length;
        float[] flat = new float[d0 * d1 * d2];
        int idx = 0;
        for (int i = 0; i < d0; i++) {
            for (int j = 0; j < d1; j++) {
                for (int k = 0; k < d2; k++) {
                    flat[idx++] = (float) a[i][j][k];
                }
            }
        }
        return flat;
    }

    private static double maxAbsDiff(float[] a, float[] b) {
        assertEquals(a.length, b.length, "array length mismatch");
        double max = 0.0;
        for (int i = 0; i < a.length; i++) {
            max = Math.max(max, Math.abs((double) a[i] - (double) b[i]));
        }
        return max;
    }

    private static float[] toFloatArray(Tensor t) {
        try (Tensor c = t.to(Device.CPU()).contiguous()) {
            return c.floatArray();
        }
    }

    // -----------------------------------------------------------------------
    // 1. Analytical numerical parity (bias=true & bias=false)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenDeterministicWeightsWithBiasWhenForwardThenMatchesPyTorchEquations() {
        // Given
        int L = 4, N = 2, Hin = 3, H = 2;
        double[][] wIh = {
                { 0.15, -0.25,  0.30},
                {-0.10,  0.40, -0.20},
                { 0.22,  0.11, -0.35},
                {-0.45,  0.18,  0.27},
                { 0.33, -0.19,  0.08},
                {-0.12,  0.51, -0.29}
        };
        double[][] wHh = {
                { 0.20, -0.15},
                { 0.35,  0.10},
                {-0.25,  0.40},
                { 0.12, -0.33},
                { 0.44,  0.21},
                {-0.18,  0.28}
        };
        double[] bIh = {0.05, -0.10, 0.15, -0.20, 0.25, -0.30};
        double[] bHh = {-0.07, 0.14, -0.21, 0.28, -0.35, 0.42};

        double[][][] xArr = new double[L][N][Hin];
        for (int t = 0; t < L; t++) {
            for (int n = 0; n < N; n++) {
                for (int c = 0; c < Hin; c++) {
                    xArr[t][n][c] = 0.3 * (t + 1) - 0.5 * n + 0.2 * (c - 1);
                }
            }
        }
        double[][] h0Arr = {
                {0.25, -0.40},
                {-0.15, 0.60}
        };
        double[][][] expectedOut = referenceGru(xArr, h0Arr, wIh, wHh, bIh, bHh);

        try (GRULayer gru = Layer.gru(Hin, H);
             Tensor wIhT = Tensor.of(flatten2d(wIh), 3L * H, Hin);
             Tensor wHhT = Tensor.of(flatten2d(wHh), 3L * H, H);
             Tensor bIhT = Tensor.of(flatten1d(bIh), 3L * H);
             Tensor bHhT = Tensor.of(flatten1d(bHh), 3L * H);
             Tensor x = Tensor.of(flatten3d(xArr), L, N, Hin);
             Tensor h0 = Tensor.of(flatten2d(h0Arr), 1, N, H)) {

            gru.loadStateDict(Map.of(
                    "weight_ih_l0", wIhT,
                    "weight_hh_l0", wHhT,
                    "bias_ih_l0", bIhT,
                    "bias_hh_l0", bHhT
            ), true);

            // When
            try (var res = gru.forward(x, h0)) {
                // Then
                assertArrayEquals(new long[]{L, N, H}, res.output().shape());
                assertArrayEquals(new long[]{1, N, H}, res.hidden().shape());

                float[] actualOut = toFloatArray(res.output());
                float[] actualHn = toFloatArray(res.hidden());
                float[] expectedOutFlat = flatten3d(expectedOut);
                float[] expectedHnFlat = flatten2d(expectedOut[L - 1]);

                assertTrue(maxAbsDiff(actualOut, expectedOutFlat) < 1e-5,
                        "output max abs diff too large: " + maxAbsDiff(actualOut, expectedOutFlat));
                assertTrue(maxAbsDiff(actualHn, expectedHnFlat) < 1e-5,
                        "h_n max abs diff too large: " + maxAbsDiff(actualHn, expectedHnFlat));
            }
        }
    }

    @Test
    public void testGivenDeterministicWeightsWithoutBiasWhenForwardThenMatchesPyTorchEquations() {
        // Given
        int L = 3, N = 2, Hin = 3, H = 2;
        double[][] wIh = {
                { 0.30, -0.10,  0.20},
                {-0.20,  0.25, -0.15},
                { 0.10,  0.35, -0.40},
                {-0.30,  0.15,  0.25},
                { 0.45, -0.20,  0.10},
                {-0.05,  0.30, -0.25}
        };
        double[][] wHh = {
                { 0.15, -0.20},
                { 0.25,  0.30},
                {-0.10,  0.35},
                { 0.40, -0.15},
                { 0.20,  0.10},
                {-0.35,  0.25}
        };
        double[][][] xArr = new double[L][N][Hin];
        for (int t = 0; t < L; t++) {
            for (int n = 0; n < N; n++) {
                for (int c = 0; c < Hin; c++) {
                    xArr[t][n][c] = -0.4 + 0.25 * t + 0.3 * n - 0.15 * c;
                }
            }
        }
        double[][] h0Zeros = new double[N][H];
        double[][][] expectedOut = referenceGru(xArr, h0Zeros, wIh, wHh, null, null);

        try (GRULayer gru = new GRULayer(GRULayer.options(Hin, H).bias(false));
             Tensor wIhT = Tensor.of(flatten2d(wIh), 3L * H, Hin);
             Tensor wHhT = Tensor.of(flatten2d(wHh), 3L * H, H);
             Tensor x = Tensor.of(flatten3d(xArr), L, N, Hin)) {

            assertFalse(gru.hasBias());
            assertNull(gru.biasIh(0));
            assertNull(gru.biasHh(0));

            gru.loadStateDict(Map.of(
                    "weight_ih_l0", wIhT,
                    "weight_hh_l0", wHhT
            ), true);

            // When
            try (var res = gru.forwardWithState(x)) {
                // Then
                float[] actualOut = toFloatArray(res.output());
                float[] actualHn = toFloatArray(res.hidden());
                assertTrue(maxAbsDiff(actualOut, flatten3d(expectedOut)) < 1e-5);
                assertTrue(maxAbsDiff(actualHn, flatten2d(expectedOut[L - 1])) < 1e-5);
            }
        }
    }

    // -----------------------------------------------------------------------
    // 2. Shape & layout matrix (2D unbatched, 3D batched, batchFirst, multi-layer, bidirectional)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenUnbatched2DInputWhenForwardThenBatchFirstIsIgnoredAndShapesMatch() {
        // Given
        int L = 5, Hin = 4, H = 6, numLayers = 2;
        try (GRULayer gruSeqFirst = new GRULayer(GRULayer.options(Hin, H)
                     .numLayers(numLayers).batchFirst(false).bidirectional(true));
             GRULayer gruBatchFirst = new GRULayer(GRULayer.options(Hin, H)
                     .numLayers(numLayers).batchFirst(true).bidirectional(true));
             Tensor x2d = Tensor.randn(L, Hin);
             Tensor h02d = Tensor.randn(2L * numLayers, H)) {

            // Copy identical weights from gruSeqFirst into gruBatchFirst
            Map<String, Tensor> state = extractStateDict(gruSeqFirst);
            try {
                gruBatchFirst.loadStateDict(state, true);
            } finally {
                state.values().forEach(Tensor::close);
            }

            // When
            try (var r1 = gruSeqFirst.forward(x2d, h02d);
                 var r2 = gruBatchFirst.forward(x2d, h02d);
                 Tensor r1Only = gruSeqFirst.forward(x2d)) {

                // Then
                assertArrayEquals(new long[]{L, 2L * H}, r1.output().shape());
                assertArrayEquals(new long[]{2L * numLayers, H}, r1.hidden().shape());
                assertArrayEquals(new long[]{L, 2L * H}, r2.output().shape());
                assertArrayEquals(new long[]{2L * numLayers, H}, r2.hidden().shape());
                assertArrayEquals(new long[]{L, 2L * H}, r1Only.shape());

                assertTrue(maxAbsDiff(toFloatArray(r1.output()), toFloatArray(r2.output())) < 1e-5);
                assertTrue(maxAbsDiff(toFloatArray(r1.hidden()), toFloatArray(r2.hidden())) < 1e-5);
            }
        }
    }

    @Test
    public void testGivenBatchFirstTrueWhenForwardThenMatchesTransposedSeqFirst() {
        // Given
        int L = 6, N = 3, Hin = 5, H = 7, numLayers = 3;
        try (GRULayer gruSeqFirst = new GRULayer(GRULayer.options(Hin, H)
                     .numLayers(numLayers).batchFirst(false).bidirectional(true));
             GRULayer gruBatchFirst = new GRULayer(GRULayer.options(Hin, H)
                     .numLayers(numLayers).batchFirst(true).bidirectional(true));
             Tensor xSeqFirst = Tensor.randn(L, N, Hin);
             Tensor xBatchFirst = xSeqFirst.transpose(0, 1).contiguous();
             Tensor h0 = Tensor.randn(2L * numLayers, N, H)) {

            assertEquals(Hin, gruBatchFirst.inputSize());
            assertEquals(H, gruBatchFirst.hiddenSize());
            assertEquals(numLayers, gruBatchFirst.numLayers());
            assertTrue(gruBatchFirst.hasBias());
            assertTrue(gruBatchFirst.isBatchFirst());
            assertTrue(gruBatchFirst.isBidirectional());
            assertEquals(2, gruBatchFirst.numDirections());
            assertEquals(0.0, gruBatchFirst.dropout());

            Map<String, Tensor> state = extractStateDict(gruSeqFirst);
            try {
                gruBatchFirst.loadStateDict(state, true);
            } finally {
                state.values().forEach(Tensor::close);
            }

            // When
            try (var rSeq = gruSeqFirst.forward(xSeqFirst, h0);
                 var rBatch = gruBatchFirst.forward(xBatchFirst, h0);
                 Tensor rBatchTransposed = rBatch.output().transpose(0, 1).contiguous()) {

                // Then
                assertArrayEquals(new long[]{L, N, 2L * H}, rSeq.output().shape());
                assertArrayEquals(new long[]{N, L, 2L * H}, rBatch.output().shape());
                assertArrayEquals(new long[]{2L * numLayers, N, H}, rSeq.hidden().shape());
                assertArrayEquals(new long[]{2L * numLayers, N, H}, rBatch.hidden().shape());

                assertTrue(maxAbsDiff(toFloatArray(rSeq.output()), toFloatArray(rBatchTransposed)) < 1e-5);
                assertTrue(maxAbsDiff(toFloatArray(rSeq.hidden()), toFloatArray(rBatch.hidden())) < 1e-5);
            }
        }
    }

    @Test
    public void testGivenOptionsWithFloat64DtypeOnlyWhenConstructedThenParametersAndOutputsAreFloat64() {
        // Given
        try (GRULayer gru = Layer.gru(GRULayer.options(4, 5).dtype(ScalarType.Double));
             Tensor wIh = gru.weightIh(0);
             Tensor x = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), 3, 2, 4)) {

            // When
            try (var res = gru.forwardWithState(x)) {
                // Then
                assertEquals(ScalarType.Double, wIh.dtype());
                assertEquals(ScalarType.Double, res.output().dtype());
                assertEquals(ScalarType.Double, res.hidden().dtype());
                assertArrayEquals(new long[]{3, 2, 5}, res.output().shape());
                assertArrayEquals(new long[]{1, 2, 5}, res.hidden().shape());
            }
        }
    }

    // -----------------------------------------------------------------------
    // 3. Hidden state continuity (chunked carryover vs single-pass)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenChunkedSequenceWhenCarryingHiddenStateThenMatchesSinglePass() {
        // Given
        int L = 8, split = 3, N = 2, Hin = 4, H = 5, numLayers = 2;
        try (GRULayer gru = Layer.gru(Hin, H, numLayers);
             Tensor full = Tensor.randn(L, N, Hin);
             Index firstSlice = Index.slice(0, split);
             Index secondSlice = Index.slice(split, L);
             Tensor chunk1 = full.get(firstSlice);
             Tensor chunk2 = full.get(secondSlice)) {

            gru.eval();

            // When
            try (var fullRes = gru.forwardWithState(full);
                 var c1Res = gru.forwardWithState(chunk1);
                 var c2Res = gru.forward(chunk2, c1Res.hidden());
                 Tensor fullFirst = fullRes.output().get(firstSlice);
                 Tensor fullSecond = fullRes.output().get(secondSlice)) {

                // Then
                assertTrue(maxAbsDiff(toFloatArray(fullFirst), toFloatArray(c1Res.output())) < 1e-5);
                assertTrue(maxAbsDiff(toFloatArray(fullSecond), toFloatArray(c2Res.output())) < 1e-5);
                assertTrue(maxAbsDiff(toFloatArray(fullRes.hidden()), toFloatArray(c2Res.hidden())) < 1e-5);
            }
        }
    }

    // -----------------------------------------------------------------------
    // 4. Dropout train vs eval mode
    // -----------------------------------------------------------------------

    @Test
    public void testGivenMultiLayerGruWithDropoutWhenSwitchingTrainAndEvalThenBehaviorMatchesMode() {
        // Given
        try (GRULayer gru = new GRULayer(GRULayer.options(8, 16).numLayers(2).dropout(0.5));
             Tensor x = Tensor.randn(10, 4, 8)) {

            assertTrue(gru.isTraining());

            // When — repeated train() calls
            boolean differedInTrain = false;
            try (Tensor first = gru.forward(x)) {
                float[] firstArr = toFloatArray(first);
                for (int i = 0; i < 5; i++) {
                    try (Tensor next = gru.forward(x)) {
                        if (maxAbsDiff(firstArr, toFloatArray(next)) > 0.0) {
                            differedInTrain = true;
                            break;
                        }
                    }
                }
            }
            assertTrue(differedInTrain, "Expected non-deterministic outputs with dropout=0.5 in train() mode");

            // When — eval() mode
            gru.eval();
            assertFalse(gru.isTraining());
            try (Tensor e1 = gru.forward(x);
                 Tensor e2 = gru.forward(x)) {
                // Then
                assertEquals(0.0, maxAbsDiff(toFloatArray(e1), toFloatArray(e2)),
                        "Expected bit-identical outputs in eval() mode");
            }

            // Re-enable train()
            gru.train();
            assertTrue(gru.isTraining());
        }
    }

    // -----------------------------------------------------------------------
    // 5. Validation & error paths
    // -----------------------------------------------------------------------

    @Test
    public void testGivenInvalidOptionsWhenConstructedThenThrowsIllegalArgumentException() {
        assertThrows(NullPointerException.class, () -> new GRULayer((GRULayer.Options) null));
        assertThrows(IllegalArgumentException.class, () -> new GRULayer(0, 4));
        assertThrows(IllegalArgumentException.class, () -> new GRULayer(-1, 4));
        assertThrows(IllegalArgumentException.class, () -> new GRULayer(4, 0));
        assertThrows(IllegalArgumentException.class, () -> new GRULayer(4, -2));
        assertThrows(IllegalArgumentException.class, () -> new GRULayer(4, 4, 0));
        assertThrows(IllegalArgumentException.class, () -> new GRULayer(4, 4, -1));
        assertThrows(IllegalArgumentException.class,
                () -> new GRULayer(GRULayer.options(4, 4).numLayers(2).dropout(-0.1)));
        assertThrows(IllegalArgumentException.class,
                () -> new GRULayer(GRULayer.options(4, 4).numLayers(2).dropout(1.1)));
        assertThrows(IllegalArgumentException.class,
                () -> new GRULayer(GRULayer.options(4, 4).numLayers(2).dropout(Double.NaN)));

        // Non-zero dropout with numLayers == 1 logs a warning and succeeds (PyTorch parity)
        try (GRULayer warnOnly = new GRULayer(GRULayer.options(4, 4).numLayers(1).dropout(0.2))) {
            assertEquals(1, warnOnly.numLayers());
            assertEquals(0.2, warnOnly.dropout());
        }
    }

    @Test
    public void testGivenInvalidInputsOrParameterAccessWhenCalledThenThrowsActionableException() {
        try (GRULayer gru = Layer.gru(4, 6);
             Tensor x1d = Tensor.randn(4);
             Tensor x4d = Tensor.randn(2, 3, 2, 4);
             Tensor xBadFeat = Tensor.randn(3, 2, 5);
             Tensor x3d = Tensor.randn(3, 2, 4);
             Tensor x2d = Tensor.randn(3, 4);
             Tensor h02d = Tensor.randn(1, 6);
             Tensor h03d = Tensor.randn(1, 2, 6);
             Tensor h0BadShape = Tensor.randn(2, 2, 6)) {

            assertThrows(NullPointerException.class, () -> gru.forward((Tensor) null));
            assertThrows(NullPointerException.class, () -> gru.forward((Tensor) null, null));
            assertThrows(RuntimeException.class, () -> gru.forward(x1d));
            assertThrows(RuntimeException.class, () -> gru.forward(x4d));
            assertThrows(RuntimeException.class, () -> gru.forward(xBadFeat));
            assertThrows(RuntimeException.class, () -> gru.forward(x3d, h02d));
            assertThrows(RuntimeException.class, () -> gru.forward(x2d, h03d));
            assertThrows(RuntimeException.class, () -> gru.forward(x3d, h0BadShape));

            assertNull(gru.parameter("does_not_exist"));
            assertThrows(IllegalArgumentException.class, () -> gru.weightIh(-1));
            assertThrows(IllegalArgumentException.class, () -> gru.weightIh(1));
            assertThrows(IllegalArgumentException.class, () -> gru.weightIh(0, true));
            assertThrows(IllegalArgumentException.class, () -> gru.weightHh(0, true));
            assertThrows(IllegalArgumentException.class, () -> gru.biasIh(0, true));
            assertThrows(IllegalArgumentException.class, () -> gru.biasHh(0, true));
        }
    }

    @Test
    public void testGivenUnbatched2DLengthOneInputWhenForwardThenSequenceDimIsNotCollapsed() {
        // Given: L=1 unbatched input; verify C++ squeeze(batch_dim) does not collapse L=1
        int L = 1, Hin = 4, H = 5;
        try (GRULayer seqFirst = Layer.gru(GRULayer.options(Hin, H).numLayers(2).bidirectional(true).batchFirst(false));
             GRULayer batchFirst = Layer.gru(GRULayer.options(Hin, H).numLayers(2).bidirectional(true).batchFirst(true));
             Tensor x = Tensor.randn(L, Hin);
             Tensor h0 = Tensor.randn(4, H)) {
            seqFirst.eval();
            batchFirst.eval();

            // When / Then
            try (var r1 = seqFirst.forward(x, h0);
                 var r2 = batchFirst.forward(x, h0)) {
                assertArrayEquals(new long[]{1, 10}, r1.output().shape());
                assertArrayEquals(new long[]{4, 5}, r1.hidden().shape());
                assertArrayEquals(new long[]{1, 10}, r2.output().shape());
                assertArrayEquals(new long[]{4, 5}, r2.hidden().shape());
                // Also verify Output.close() is idempotent
                r1.close();
                r1.close();
            }
        }
    }

    @Test
    public void testGivenClosedGruLayerWhenInvokedThenThrowsIllegalStateException() {
        // Given
        GRULayer gru = Layer.gru(4, 6);
        gru.close();
        gru.close(); // idempotent

        GRULayer noBiasClosed = Layer.gru(GRULayer.options(4, 6).bias(false));
        noBiasClosed.close();

        try (Tensor x = Tensor.randn(3, 2, 4)) {
            // When / Then
            assertEquals("GRULayer(closed)", gru.toString());
            assertThrows(IllegalStateException.class, gru::module);
            assertThrows(IllegalStateException.class, gru::name);
            assertThrows(IllegalStateException.class, () -> gru.forward(x));
            assertThrows(IllegalStateException.class, () -> gru.forwardWithState(x));
            assertThrows(IllegalStateException.class, () -> gru.forward(x, null));
            assertThrows(IllegalStateException.class, gru::flattenParameters);
            assertThrows(IllegalStateException.class, gru::eval);
            assertThrows(IllegalStateException.class, gru::train);
            assertThrows(IllegalStateException.class, gru::isTraining);
            assertThrows(IllegalStateException.class, () -> gru.parameter("weight_ih_l0"));
            assertThrows(IllegalStateException.class, () -> gru.loadStateDict(Map.of(), false));
            assertThrows(IllegalStateException.class, () -> gru.to(Device.CPU()));
            assertThrows(IllegalStateException.class, () -> noBiasClosed.biasIh(0));
            assertThrows(IllegalStateException.class, () -> noBiasClosed.biasHh(0));
        }
    }

    @Test
    public void testGivenInvalidDeviceInOptionsWhenConstructedThenThrowsAndDoesNotSilentlyFallback() {
        // Given: an unavailable CUDA device index (fails on both CPU-only and GPU hosts)
        Device badDevice = Device.CUDA((byte) 99);

        // When / Then
        assertThrows(RuntimeException.class, () ->
                new GRULayer(GRULayer.options(4, 5).device(badDevice)));
    }

    // -----------------------------------------------------------------------
    // 6. Autograd & training convergence
    // -----------------------------------------------------------------------

    private static final class SequenceSumNet extends LayerBlock {
        final GRULayer gru;
        final LinearLayer head;

        SequenceSumNet(int inputSize, int hiddenSize) {
            super("SequenceSumNet");
            this.gru = new GRULayer(GRULayer.options(inputSize, hiddenSize).batchFirst(true));
            this.head = new LinearLayer(hiddenSize, 1);
            add("gru", gru);
            add("head", head);
        }

        @Override
        public Tensor forward(Tensor input) {
            try (var res = gru.forwardWithState(input);
                 Tensor lastHidden = res.hidden().get(Index.of(-1))) {
                return head.forward(lastHidden);
            }
        }
    }

    @Test
    public void testGivenSequenceRegressionTaskWhenTrainedWithAdamThenLossDecreasesAndWeightsUpdate() {
        // Given: learn the sum of a 4-step scalar sequence y = sum_t x_t
        int N = 16, L = 4, Hin = 1, H = 8;
        float[] xData = new float[N * L];
        float[] yData = new float[N];
        for (int n = 0; n < N; n++) {
            float sum = 0.0f;
            for (int t = 0; t < L; t++) {
                float v = (float) Math.sin(0.7 * n + 0.5 * t) * 0.5f;
                xData[n * L + t] = v;
                sum += v;
            }
            yData[n] = sum;
        }

        SequenceSumNet net = new SequenceSumNet(Hin, H);
        Model model = new Model(net);
        Optimizer optimizer = Optimizer.adam(model.net(), 0.05).build();
        Loss mse = Loss.mse();

        float[] wIhBefore;
        float[] wHhBefore;
        try (Tensor wIh = net.gru.weightIh(0);
             Tensor wHh = net.gru.weightHh(0)) {
            wIhBefore = toFloatArray(wIh);
            wHhBefore = toFloatArray(wHh);
        }

        try (Tensor x = Tensor.of(xData, N, L, Hin);
             Tensor y = Tensor.of(yData, N, 1)) {

            float initialLoss = Float.NaN;
            float finalLoss = Float.NaN;

            // When
            for (int step = 0; step < 80; step++) {
                optimizer.zeroGrad();
                try (Tensor pred = net.forward(x);
                     Tensor loss = mse.apply(pred, y)) {
                    float val = loss.floatValue();
                    if (step == 0) initialLoss = val;
                    finalLoss = val;
                    loss.backward();
                    optimizer.step();
                }
            }

            // Then
            assertTrue(finalLoss < initialLoss * 0.2f,
                    "Expected >80% loss reduction; initial=" + initialLoss + ", final=" + finalLoss);

            try (Tensor wIhAfter = net.gru.weightIh(0);
                 Tensor wHhAfter = net.gru.weightHh(0)) {
                assertTrue(maxAbsDiff(wIhBefore, toFloatArray(wIhAfter)) > 1e-4,
                        "Expected weight_ih_l0 to update via BPTT");
                assertTrue(maxAbsDiff(wHhBefore, toFloatArray(wHhAfter)) > 1e-4,
                        "Expected weight_hh_l0 to update via BPTT");
            }
        }
    }

    @Test
    public void testGivenUnbatched2DInputWhenBackwardThenGradientsFlowThroughShim() {
        // Given: verify 2D unsqueeze/squeeze C++ shim preserves autograd
        int L = 5, Hin = 3, H = 4;
        SequentialBlock net = new SequentialBlock(
                Layer.gru(GRULayer.options(Hin, H).batchFirst(true))
        );
        Model model = new Model(net);
        Optimizer optimizer = Optimizer.adam(model.net(), 0.05).build();
        Loss mse = Loss.mse();

        try (Tensor x = Tensor.randn(L, Hin);
             Tensor target = Tensor.zeros(L, H)) {
            float firstLoss = Float.NaN;
            float lastLoss = Float.NaN;

            // When
            for (int step = 0; step < 30; step++) {
                optimizer.zeroGrad();
                try (Tensor out = net.forward(x);
                     Tensor loss = mse.apply(out, target)) {
                    float val = loss.floatValue();
                    if (step == 0) firstLoss = val;
                    lastLoss = val;
                    loss.backward();
                    optimizer.step();
                }
            }

            // Then
            assertTrue(lastLoss < firstLoss * 0.5f,
                    "Expected 2D unbatched BPTT loss reduction; first=" + firstLoss + ", last=" + lastLoss);
        }
    }

    // -----------------------------------------------------------------------
    // 7. StateDict, SafeTensors & archive serialization roundtrip
    // -----------------------------------------------------------------------

    @Test
    public void testGivenBidirectionalMultiLayerGruWhenRoundtrippedThroughSafeTensorsThenBitIdentical(
            @TempDir Path tempDir) throws Exception {
        // Given
        GRULayer.Options opts = GRULayer.options(5, 4)
                .numLayers(2)
                .bidirectional(true)
                .batchFirst(true);

        Path sfPath = tempDir.resolve("gru_weights.safetensors");
        try (GRULayer src = new GRULayer(opts);
             GRULayer dst = new GRULayer(opts);
             Tensor x = Tensor.randn(3, 6, 5)) {

            src.eval();
            dst.eval();

            // Verify parameter shapes match PyTorch spec
            try (Tensor w0 = src.weightIh(0);
                 Tensor w0r = src.weightIh(0, true);
                 Tensor w1 = src.weightIh(1);
                 Tensor w1r = src.weightIh(1, true);
                 Tensor wh1 = src.weightHh(1);
                 Tensor b0 = src.biasIh(0);
                 Tensor b1r = src.biasHh(1, true)) {
                assertArrayEquals(new long[]{12, 5}, w0.shape());
                assertArrayEquals(new long[]{12, 5}, w0r.shape());
                assertArrayEquals(new long[]{12, 8}, w1.shape());   // D * H_out = 8
                assertArrayEquals(new long[]{12, 8}, w1r.shape());
                assertArrayEquals(new long[]{12, 4}, wh1.shape());
                assertArrayEquals(new long[]{12}, b0.shape());
                assertArrayEquals(new long[]{12}, b1r.shape());
            }

            Map<String, Tensor> exported = extractStateDict(src);
            try {
                new SafeTensors(exported, Map.of("model", "gru-test")).write(sfPath.toString());
            } finally {
                exported.values().forEach(Tensor::close);
            }

            // When
            SafeTensors loaded = SafeTensors.read(sfPath.toString(), Device.CPU());
            try {
                dst.loadStateDict(loaded.tensors(), true);
            } finally {
                loaded.tensors().values().forEach(Tensor::close);
            }

            // Verify strict rejection on missing/unexpected key
            assertThrows(RuntimeException.class, () -> {
                try (Tensor dummy = Tensor.zeros(12, 5)) {
                    dst.loadStateDict(Map.of("unexpected_key", dummy), true);
                }
            });

            // Verify non-strict loadStateDict updates subset and ignores unexpected keys
            try (Tensor customW = Tensor.zeros(12, 5);
                 Tensor extra = Tensor.zeros(1)) {
                dst.loadStateDict(Map.of("weight_ih_l0", customW, "ignored_extra", extra), false);
                try (Tensor updated = dst.weightIh(0)) {
                    assertEquals(0.0, maxAbsDiff(new float[12 * 5], toFloatArray(updated)));
                }
            }
            // Reload full state dict before final parity assertion
            SafeTensors reloaded = SafeTensors.read(sfPath.toString(), Device.CPU());
            try {
                dst.loadStateDict(reloaded.tensors(), true);
            } finally {
                reloaded.tensors().values().forEach(Tensor::close);
            }

            // Then
            try (var rSrc = src.forwardWithState(x);
                 var rDst = dst.forwardWithState(x)) {
                assertEquals(0.0, maxAbsDiff(toFloatArray(rSrc.output()), toFloatArray(rDst.output())));
                assertEquals(0.0, maxAbsDiff(toFloatArray(rSrc.hidden()), toFloatArray(rDst.hidden())));
            }
        }
    }

    @Test
    public void testGivenLayerBlockWithGruWhenSavedAndLoadedThenOutputsAreBitIdentical(
            @TempDir Path tempDir) {
        // Given
        Path archivePath = tempDir.resolve("gru_block.pt");
        SequenceSumNet src = new SequenceSumNet(4, 6);
        SequenceSumNet dst = new SequenceSumNet(4, 6);
        src.eval();
        dst.eval();

        // When
        src.save(archivePath.toString());
        dst.load(archivePath.toString());
        dst.gru.flattenParameters();

        try (Tensor x = Tensor.randn(2, 5, 4);
             Tensor outSrc = src.forward(x);
             Tensor outDst = dst.forward(x)) {
            // Then
            assertEquals(0.0, maxAbsDiff(toFloatArray(outSrc), toFloatArray(outDst)));
        }
    }

    // -----------------------------------------------------------------------
    // 8. SequentialBlock & AutoScope hygiene
    // -----------------------------------------------------------------------

    @Test
    public void testGivenGruInsideSequentialBlockWhenRunInAutoScopeThenScopeDepthRestoresCleanly() {
        // Given
        SequentialBlock net = new SequentialBlock(
                Layer.embedding(32, 8),
                Layer.gru(GRULayer.options(8, 12).numLayers(2).batchFirst(true).bidirectional(true)),
                Layer.linear(24, 5)
        );
        net.eval();

        int baselineDepth = Tensor.scopeDepth();

        // When: push/pop AutoScope on Tensor's thread-local stack for deterministic cleanup
        for (int i = 0; i < 100; i++) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try (var noGrad = Tensor.noGradGuard()) {
                assertEquals(baselineDepth + 1, Tensor.scopeDepth());
                Tensor tokens = Tensor.of(new long[]{1, 2, 3, 4, 5, 6}, 2, 3);
                Tensor logits = net.forward(tokens);
                assertArrayEquals(new long[]{2, 3, 5}, logits.shape());
            } finally {
                Tensor.pop();
            }
        }
        assertEquals(baselineDepth, Tensor.scopeDepth());

        // Also test GRULayer.Output.promoteToParent() with active nested Tensor scopes
        try (GRULayer gru = Layer.gru(GRULayer.options(4, 6).batchFirst(true))) {
            AutoScope outer = new AutoScope();
            Tensor.push(outer);
            try {
                assertEquals(baselineDepth + 1, Tensor.scopeDepth());
                GRULayer.Output promoted;
                AutoScope inner = new AutoScope();
                Tensor.push(inner);
                try {
                    assertEquals(baselineDepth + 2, Tensor.scopeDepth());
                    Tensor x = Tensor.randn(2, 3, 4);
                    promoted = gru.forwardWithState(x).promoteToParent();
                } finally {
                    Tensor.pop();
                }
                assertEquals(baselineDepth + 1, Tensor.scopeDepth());
                // Promoted tensors must remain valid after inner scope closes
                assertArrayEquals(new long[]{2, 3, 6}, promoted.output().shape());
                assertArrayEquals(new long[]{1, 2, 6}, promoted.hidden().shape());
            } finally {
                Tensor.pop();
            }
        }

        // Then
        assertEquals(baselineDepth, Tensor.scopeDepth());
    }

    // -----------------------------------------------------------------------
    // 9. CUDA / cuDNN parity & backward pass
    // -----------------------------------------------------------------------

    @Test
    @Tag("cuda")
    public void testGivenCudaDeviceWhenRunningGruForwardAndBackwardThenMatchesCpuAndRunsCuDnn() {
        Assumptions.assumeTrue(CUDA.isAvailable() && CUDA.deviceCount() > 0,
                "CUDA device not available");

        Device cuda = Device.CUDA((byte) 0);
        GRULayer.Options opts = GRULayer.options(8, 12)
                .numLayers(2)
                .batchFirst(true)
                .bidirectional(true);

        try (GRULayer cpuGru = new GRULayer(opts);
             GRULayer cudaGru = new GRULayer(opts);
             Tensor xCpu = Tensor.randn(3, 5, 8);
             Tensor h0Cpu = Tensor.randn(4, 3, 12)) {

            Map<String, Tensor> state = extractStateDict(cpuGru);
            try {
                cudaGru.loadStateDict(state, true);
            } finally {
                state.values().forEach(Tensor::close);
            }

            cudaGru.to(cuda);
            cudaGru.flattenParameters();
            cpuGru.eval();
            cudaGru.eval();

            // FP32 CPU vs CUDA parity
            try (Tensor xGpu = xCpu.to(cuda);
                 Tensor h0Gpu = h0Cpu.to(cuda);
                 var rCpu = cpuGru.forward(xCpu, h0Cpu);
                 var rGpu = cudaGru.forward(xGpu, h0Gpu)) {

                assertTrue(rGpu.output().device().isCUDA());
                assertTrue(rGpu.hidden().device().isCUDA());
                // cuDNN computes FP32 at reduced precision (about 2e-4 apart on an A100); FP64 is compared below
                assertTrue(maxAbsDiff(toFloatArray(rCpu.output()), toFloatArray(rGpu.output())) < 1e-3);
                assertTrue(maxAbsDiff(toFloatArray(rCpu.hidden()), toFloatArray(rGpu.hidden())) < 1e-3);
            }

            cpuGru.to(Device.CPU(), ScalarType.Double);
            cudaGru.to(cuda, ScalarType.Double);
            cudaGru.flattenParameters();
            try (Tensor x = xCpu.to(ScalarType.Double);
                 Tensor h0 = h0Cpu.to(ScalarType.Double);
                 Tensor xGpu = x.to(cuda);
                 Tensor h0Gpu = h0.to(cuda);
                 var rCpu = cpuGru.forward(x, h0);
                 var rGpu = cudaGru.forward(xGpu, h0Gpu);
                 Tensor expected = rCpu.output().to(ScalarType.Float);
                 Tensor actual = rGpu.output().to(ScalarType.Float)) {
                assertTrue(maxAbsDiff(toFloatArray(expected), toFloatArray(actual)) < 1e-6);
            }
            cudaGru.to(cuda, ScalarType.Float);
            cudaGru.flattenParameters();

            // CUDA backward pass
            cudaGru.train();
            try (Tensor xGpu = xCpu.to(cuda);
                 var rGpu = cudaGru.forwardWithState(xGpu);
                 Tensor loss = rGpu.output().mean()) {
                loss.backward();
            }

            // FP16 forward on CUDA
            try (GRULayer fp16Gru = new GRULayer(GRULayer.options(8, 16)
                         .device(cuda).dtype(ScalarType.Half).batchFirst(true));
                 Tensor xHalf = Tensor.randn(new Tensor.Options().device(cuda).dtype(ScalarType.Half), 2, 4, 8);
                 var rHalf = fp16Gru.forwardWithState(xHalf)) {
                assertEquals(ScalarType.Half, rHalf.output().dtype());
                assertTrue(rHalf.output().device().isCUDA());
                assertArrayEquals(new long[]{2, 4, 16}, rHalf.output().shape());
            }
        }
    }

    // -----------------------------------------------------------------------
    // Test utilities
    // -----------------------------------------------------------------------

    private static Map<String, Tensor> extractStateDict(GRULayer gru) {
        Map<String, Tensor> dict = new LinkedHashMap<>();
        int dirs = gru.numDirections();
        for (int l = 0; l < gru.numLayers(); l++) {
            for (int d = 0; d < dirs; d++) {
                boolean rev = (d == 1);
                String suffix = rev ? "_l" + l + "_reverse" : "_l" + l;
                try (Tensor wIh = gru.weightIh(l, rev);
                     Tensor wHh = gru.weightHh(l, rev)) {
                    dict.put("weight_ih" + suffix, wIh.copy());
                    dict.put("weight_hh" + suffix, wHh.copy());
                }
                if (gru.hasBias()) {
                    try (Tensor bIh = gru.biasIh(l, rev);
                         Tensor bHh = gru.biasHh(l, rev)) {
                        dict.put("bias_ih" + suffix, bIh.copy());
                        dict.put("bias_hh" + suffix, bHh.copy());
                    }
                }
            }
        }
        return dict;
    }
}
