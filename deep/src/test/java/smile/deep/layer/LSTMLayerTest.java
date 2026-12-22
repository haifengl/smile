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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, numerical parity, packed sequence, projection, autograd, serialization,
 * and lifecycle tests for {@link LSTMLayer}.
 */
public class LSTMLayerTest {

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

    private static double sigmoid(double x) {
        return 1.0 / (1.0 + Math.exp(-x));
    }

    /**
     * Pure-Java double-precision reference for a single-layer unidirectional
     * PyTorch LSTM (with optional projection {@code wHr}):
     * returns {@code {output (L, N, H_out), h_n (N, H_out), c_n (N, H_cell)}}.
     */
    private static double[][] referenceLstmSingleLayer(
            float[] xLnh, int L, int N, int H_in, int H_cell, int H_out,
            float[] wIh, float[] wHh, float[] bIh, float[] bHh, float[] wHr,
            float[] h0Nh, float[] c0Nc) {
        double[] hPrev = new double[N * H_out];
        double[] cPrev = new double[N * H_cell];
        if (h0Nh != null) {
            for (int i = 0; i < h0Nh.length; i++) hPrev[i] = h0Nh[i];
        }
        if (c0Nc != null) {
            for (int i = 0; i < c0Nc.length; i++) cPrev[i] = c0Nc[i];
        }
        double[] out = new double[L * N * H_out];
        double[] gi = new double[4 * H_cell];
        double[] gh = new double[4 * H_cell];
        double[] hUnproj = new double[H_cell];

        for (int t = 0; t < L; t++) {
            for (int n = 0; n < N; n++) {
                int xBase = (t * N + n) * H_in;
                int hBase = n * H_out;
                int cBase = n * H_cell;

                for (int r = 0; r < 4 * H_cell; r++) {
                    double sI = bIh != null ? bIh[r] : 0.0;
                    for (int k = 0; k < H_in; k++) {
                        sI += wIh[r * H_in + k] * xLnh[xBase + k];
                    }
                    gi[r] = sI;

                    double sH = bHh != null ? bHh[r] : 0.0;
                    for (int k = 0; k < H_out; k++) {
                        sH += wHh[r * H_out + k] * hPrev[hBase + k];
                    }
                    gh[r] = sH;
                }

                for (int j = 0; j < H_cell; j++) {
                    double iGate = sigmoid(gi[j] + gh[j]);
                    double fGate = sigmoid(gi[H_cell + j] + gh[H_cell + j]);
                    double gGate = Math.tanh(gi[2 * H_cell + j] + gh[2 * H_cell + j]);
                    double oGate = sigmoid(gi[3 * H_cell + j] + gh[3 * H_cell + j]);
                    double cNew = fGate * cPrev[cBase + j] + iGate * gGate;
                    cPrev[cBase + j] = cNew;
                    hUnproj[j] = oGate * Math.tanh(cNew);
                }

                if (wHr != null) {
                    for (int p = 0; p < H_out; p++) {
                        double s = 0.0;
                        for (int j = 0; j < H_cell; j++) {
                            s += wHr[p * H_cell + j] * hUnproj[j];
                        }
                        hPrev[hBase + p] = s;
                    }
                } else {
                    System.arraycopy(hUnproj, 0, hPrev, hBase, H_out);
                }
                System.arraycopy(hPrev, hBase, out, (t * N + n) * H_out, H_out);
            }
        }
        return new double[][]{out, hPrev, cPrev};
    }

    private static void assertClose(double[] expected, float[] actual, double tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    private static void assertClose(float[] expected, float[] actual, float tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    // -----------------------------------------------------------------------
    // 1. Numerical parity against pure-Java PyTorch LSTM reference
    // -----------------------------------------------------------------------

    @Test
    public void testGivenSingleLayerLstmWhenForwardWithStateThenMatchesReferenceEquations() {
        try (var scope = scoped();
             var lstm = new LSTMLayer(4, 5)) {
            int L = 6, N = 3, H_in = 4, H_cell = 5;
            Tensor x = Tensor.randn(L, N, H_in);
            Tensor h0 = Tensor.randn(1, N, H_cell);
            Tensor c0 = Tensor.randn(1, N, H_cell);

            try (LSTMLayer.Output out = lstm.forward(x, h0, c0)) {
                assertArrayEquals(new long[]{L, N, H_cell}, out.output().shape());
                assertArrayEquals(new long[]{1, N, H_cell}, out.hidden().shape());
                assertArrayEquals(new long[]{1, N, H_cell}, out.cell().shape());
                assertNull(lstm.weightHr(0));
                assertEquals(H_cell, lstm.outputSize());

                double[][] ref = referenceLstmSingleLayer(
                        toFloatArray(x), L, N, H_in, H_cell, H_cell,
                        toFloatArray(lstm.weightIh(0)),
                        toFloatArray(lstm.weightHh(0)),
                        toFloatArray(lstm.biasIh(0)),
                        toFloatArray(lstm.biasHh(0)),
                        null,
                        toFloatArray(h0),
                        toFloatArray(c0));

                assertClose(ref[0], toFloatArray(out.output()), 1e-5, "LSTM output");
                assertClose(ref[1], toFloatArray(out.hidden()), 1e-5, "LSTM h_n");
                assertClose(ref[2], toFloatArray(out.cell()), 1e-5, "LSTM c_n");
            }
        }
    }

    @Test
    public void testGivenLstmWithProjSizeWhenForwardThenMatchesProjectedReferenceAndShapes() {
        try (var scope = scoped();
             var lstm = Layer.lstm(LSTMLayer.options(4, 6).projSize(3))) {
            int L = 5, N = 2, H_in = 4, H_cell = 6, H_out = 3;
            assertEquals(3, lstm.projSize());
            assertEquals(3, lstm.outputSize());
            assertNotNull(lstm.weightHr(0));
            assertArrayEquals(new long[]{3, 6}, lstm.weightHr(0).shape());
            assertArrayEquals(new long[]{4 * 6, 3}, lstm.weightHh(0).shape());

            Tensor x = Tensor.randn(L, N, H_in);
            Tensor h0 = Tensor.randn(1, N, H_out);
            Tensor c0 = Tensor.randn(1, N, H_cell);

            try (LSTMLayer.Output out = lstm.forward(x, new LSTMLayer.State(h0, c0))) {
                assertArrayEquals(new long[]{L, N, H_out}, out.output().shape());
                assertArrayEquals(new long[]{1, N, H_out}, out.hidden().shape());
                assertArrayEquals(new long[]{1, N, H_cell}, out.cell().shape());

                double[][] ref = referenceLstmSingleLayer(
                        toFloatArray(x), L, N, H_in, H_cell, H_out,
                        toFloatArray(lstm.weightIh(0)),
                        toFloatArray(lstm.weightHh(0)),
                        toFloatArray(lstm.biasIh(0)),
                        toFloatArray(lstm.biasHh(0)),
                        toFloatArray(lstm.weightHr(0)),
                        toFloatArray(h0),
                        toFloatArray(c0));

                assertClose(ref[0], toFloatArray(out.output()), 1e-5, "projected LSTM output");
                assertClose(ref[1], toFloatArray(out.hidden()), 1e-5, "projected LSTM h_n");
                assertClose(ref[2], toFloatArray(out.cell()), 1e-5, "projected LSTM c_n");
            }
        }
    }

    // -----------------------------------------------------------------------
    // 2. Layouts (batchFirst, 2D unbatched), multi-layer, bidirectional, bias=false
    // -----------------------------------------------------------------------

    @Test
    public void testGivenBatchFirstAndUnbatched2DWhenForwardThenShapesAndValuesMatch() {
        try (var scope = scoped();
             var lstmLnh = Layer.lstm(LSTMLayer.options(3, 4).numLayers(2).bidirectional(true));
             var lstmNlh = Layer.lstm(LSTMLayer.options(3, 4).numLayers(2).bidirectional(true).batchFirst(true))) {
            // Copy weights from lstmLnh to lstmNlh
            Map<String, Tensor> sd = new LinkedHashMap<>();
            for (int l = 0; l < 2; l++) {
                for (boolean rev : new boolean[]{false, true}) {
                    String suf = rev ? "_l" + l + "_reverse" : "_l" + l;
                    sd.put("weight_ih" + suf, lstmLnh.weightIh(l, rev).detach());
                    sd.put("weight_hh" + suf, lstmLnh.weightHh(l, rev).detach());
                    sd.put("bias_ih" + suf, lstmLnh.biasIh(l, rev).detach());
                    sd.put("bias_hh" + suf, lstmLnh.biasHh(l, rev).detach());
                }
            }
            lstmNlh.loadStateDict(sd, true);

            // 3D batched parity
            Tensor xLnh = Tensor.randn(5, 2, 3);
            Tensor xNlh = xLnh.transpose(0, 1).contiguous();
            try (LSTMLayer.Output o1 = lstmLnh.forwardWithState(xLnh);
                 LSTMLayer.Output o2 = lstmNlh.forwardWithState(xNlh)) {
                assertArrayEquals(new long[]{5, 2, 8}, o1.output().shape());
                assertArrayEquals(new long[]{2, 5, 8}, o2.output().shape());
                assertArrayEquals(new long[]{4, 2, 4}, o1.hidden().shape());
                assertArrayEquals(new long[]{4, 2, 4}, o2.hidden().shape());
                assertArrayEquals(new long[]{4, 2, 4}, o1.cell().shape());
                assertArrayEquals(new long[]{4, 2, 4}, o2.cell().shape());

                assertClose(toFloatArray(o1.output().transpose(0, 1)), toFloatArray(o2.output()), 1e-5f, "batchFirst output");
                assertClose(toFloatArray(o1.hidden()), toFloatArray(o2.hidden()), 1e-5f, "batchFirst h_n");
                assertClose(toFloatArray(o1.cell()), toFloatArray(o2.cell()), 1e-5f, "batchFirst c_n");
            }

            // 2D unbatched input (batchFirst ignored)
            Tensor x2d = Tensor.randn(5, 3);
            Tensor h02d = Tensor.randn(4, 4);
            Tensor c02d = Tensor.randn(4, 4);
            try (LSTMLayer.Output o2dA = lstmLnh.forward(x2d, h02d, c02d);
                 LSTMLayer.Output o2dB = lstmNlh.forward(x2d, h02d, c02d)) {
                assertArrayEquals(new long[]{5, 8}, o2dA.output().shape());
                assertArrayEquals(new long[]{4, 4}, o2dA.hidden().shape());
                assertArrayEquals(new long[]{4, 4}, o2dA.cell().shape());
                assertClose(toFloatArray(o2dA.output()), toFloatArray(o2dB.output()), 1e-5f, "2D output");
                assertClose(toFloatArray(o2dA.hidden()), toFloatArray(o2dB.hidden()), 1e-5f, "2D h_n");
                assertClose(toFloatArray(o2dA.cell()), toFloatArray(o2dB.cell()), 1e-5f, "2D c_n");
            }
        }
    }

    @Test
    public void testGivenNoBiasLstmWhenForwardThenBiasAccessorsReturnNullAndForwardMatches() {
        try (var scope = scoped();
             var lstm = Layer.lstm(LSTMLayer.options(3, 4).bias(false))) {
            assertFalse(lstm.hasBias());
            assertNull(lstm.biasIh(0));
            assertNull(lstm.biasHh(0));

            Tensor x = Tensor.randn(4, 2, 3);
            Tensor y = lstm.forward(x);
            assertArrayEquals(new long[]{4, 2, 4}, y.shape());

            double[][] ref = referenceLstmSingleLayer(
                    toFloatArray(x), 4, 2, 3, 4, 4,
                    toFloatArray(lstm.weightIh(0)),
                    toFloatArray(lstm.weightHh(0)),
                    null, null, null, null, null);
            assertClose(ref[0], toFloatArray(y), 1e-5, "bias=false output");
        }
    }

    // -----------------------------------------------------------------------
    // 3. State chaining & PackedSequence parity
    // -----------------------------------------------------------------------

    @Test
    public void testGivenSplitSequenceWhenChainingStateThenMatchesFullSequencePass() {
        try (var scope = scoped();
             var lstm = Layer.lstm(LSTMLayer.options(3, 5).numLayers(2).batchFirst(true))) {
            Tensor xFull = Tensor.randn(2, 7, 3);
            Tensor x1 = xFull.narrow(1, 0, 3).contiguous();
            Tensor x2 = xFull.narrow(1, 3, 4).contiguous();

            try (LSTMLayer.Output full = lstm.forwardWithState(xFull);
                 LSTMLayer.Output part1 = lstm.forwardWithState(x1);
                 LSTMLayer.Output part2 = lstm.forward(x2, part1.state())) {
                Tensor cat = Tensor.cat(1, part1.output(), part2.output());
                assertClose(toFloatArray(full.output()), toFloatArray(cat), 1e-5f, "chained output");
                assertClose(toFloatArray(full.hidden()), toFloatArray(part2.hidden()), 1e-5f, "chained h_n");
                assertClose(toFloatArray(full.cell()), toFloatArray(part2.cell()), 1e-5f, "chained c_n");
            }
        }
    }

    @Test
    public void testGivenVariableLengthSequencesWhenPackedForwardThenMatchesIndividualUnpaddedRuns() {
        try (var scope = scoped();
             var lstm = Layer.lstm(LSTMLayer.options(4, 5).numLayers(2).bidirectional(true).batchFirst(true))) {
            // Unsorted lengths [3, 6, 2]
            Tensor s0 = Tensor.randn(3, 4);
            Tensor s1 = Tensor.randn(6, 4);
            Tensor s2 = Tensor.randn(2, 4);
            Tensor h0 = Tensor.randn(4, 3, 5);
            Tensor c0 = Tensor.randn(4, 3, 5);

            Tensor padded = PackedSequence.pad(List.of(s0, s1, s2), true);
            Tensor lengths = Tensor.of(new long[]{3, 6, 2}, 3);

            try (PackedSequence ps = PackedSequence.packPadded(padded, lengths, true, false);
                 LSTMLayer.PackedOutput packedOut = lstm.forward(ps, new LSTMLayer.State(h0, c0));
                 PackedSequence.PaddedResult unpacked = packedOut.output().padPacked(true)) {
                Tensor outPadded = unpacked.output();
                long[] outLens = unpacked.lengths().longArray();
                assertArrayEquals(new long[]{3, 6, 2}, outLens);

                Tensor[] seqs = {s0, s1, s2};
                int[] lens = {3, 6, 2};
                for (int b = 0; b < 3; b++) {
                    Tensor h0b = h0.narrow(1, b, 1).squeeze(1).contiguous();
                    Tensor c0b = c0.narrow(1, b, 1).squeeze(1).contiguous();
                    try (LSTMLayer.Output ref = lstm.forward(seqs[b], h0b, c0b)) {
                        Tensor actualOut = outPadded.narrow(0, b, 1).squeeze(0).narrow(0, 0, lens[b]);
                        Tensor actualHn = packedOut.hidden().narrow(1, b, 1).squeeze(1);
                        Tensor actualCn = packedOut.cell().narrow(1, b, 1).squeeze(1);
                        assertClose(toFloatArray(ref.output()), toFloatArray(actualOut), 1e-5f, "packed out b=" + b);
                        assertClose(toFloatArray(ref.hidden()), toFloatArray(actualHn), 1e-5f, "packed h_n b=" + b);
                        assertClose(toFloatArray(ref.cell()), toFloatArray(actualCn), 1e-5f, "packed c_n b=" + b);
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // 4. Autograd, training loop, SequentialBlock, SafeTensors round-trip
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLstmInSequentialBlockWhenTrainedWithAdamThenLossDecreasesAndGradsFlow() {
        try (var scope = scoped();
             var lstm = Layer.lstm(LSTMLayer.options(4, 6).projSize(4).batchFirst(true));
             var head = Layer.linear(4, 2)) {
            SequentialBlock net = new SequentialBlock(lstm, head);
            Tensor x = Tensor.randn(4, 5, 4).setRequireGrad(true);
            Tensor target = Tensor.randn(4, 5, 2);

            // Verify input & parameter gradients
            Tensor pred0 = net.forward(x);
            Tensor loss0Tensor = Loss.mse().apply(pred0, target);
            float initialLoss = loss0Tensor.floatValue();
            loss0Tensor.backward();

            assertTrue(x.grad().isPresent(), "input grad must be populated");
            assertTrue(lstm.weightIh(0).grad().isPresent(), "weight_ih grad must be populated");
            assertTrue(lstm.weightHh(0).grad().isPresent(), "weight_hh grad must be populated");
            assertTrue(lstm.weightHr(0).grad().isPresent(), "weight_hr grad must be populated");

            Optimizer opt = Optimizer.adam(net, 0.05).build();
            float finalLoss = initialLoss;
            // the loss falls well below 30% by 100 steps; after 30 some initializations have not
            for (int step = 0; step < 100; step++) {
                opt.zeroGrad();
                Tensor pred = net.forward(x.detach());
                Tensor loss = Loss.mse().apply(pred, target);
                finalLoss = loss.floatValue();
                loss.backward();
                opt.step();
            }
            assertTrue(finalLoss < initialLoss * 0.3f,
                    "LSTM training loss should drop substantially: initial=" + initialLoss + ", final=" + finalLoss);
        }
    }

    @Test
    public void testGivenLstmWhenSavedAndLoadedViaSafeTensorsThenOutputsMatchBitwise(@TempDir Path tempDir) throws Exception {
        try (var scope = scoped();
             var src = Layer.lstm(LSTMLayer.options(3, 5).numLayers(2).projSize(3));
             var dst = Layer.lstm(LSTMLayer.options(3, 5).numLayers(2).projSize(3))) {
            Map<String, Tensor> weights = new LinkedHashMap<>();
            for (int l = 0; l < 2; l++) {
                weights.put("weight_ih_l" + l, src.weightIh(l).detach());
                weights.put("weight_hh_l" + l, src.weightHh(l).detach());
                weights.put("bias_ih_l" + l, src.biasIh(l).detach());
                weights.put("bias_hh_l" + l, src.biasHh(l).detach());
                weights.put("weight_hr_l" + l, src.weightHr(l).detach());
            }
            Path file = tempDir.resolve("lstm.safetensors");
            new SafeTensors(weights, Map.of("model", "lstm-test")).write(file.toString());

            SafeTensors loaded = SafeTensors.read(file.toString(), Device.CPU());
            dst.loadStateDict(loaded.tensors(), true);

            Tensor x = Tensor.randn(4, 2, 3);
            assertClose(toFloatArray(src.forward(x)), toFloatArray(dst.forward(x)), 1e-6f, "SafeTensors LSTM parity");
        }
    }

    // -----------------------------------------------------------------------
    // 5. Validation, AutoScope hygiene & closed-handle guards
    // -----------------------------------------------------------------------

    @Test
    public void testGivenInvalidOptionsOrStateWhenConstructedOrCalledThenThrowsCleanly() {
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(0, 4));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(4, 0));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(4, 4, 0));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(LSTMLayer.options(4, 4).dropout(-0.1)));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(LSTMLayer.options(4, 4).dropout(1.1)));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(LSTMLayer.options(4, 4).dropout(Double.NaN)));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(LSTMLayer.options(4, 4).projSize(-1)));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(LSTMLayer.options(4, 4).projSize(4)));
        assertThrows(IllegalArgumentException.class, () -> new LSTMLayer(LSTMLayer.options(4, 4).projSize(5)));

        try (var scope = scoped();
             var lstm = new LSTMLayer(3, 4)) {
            Tensor x = Tensor.randn(4, 2, 3);
            Tensor h0 = Tensor.zeros(1, 2, 4);
            Tensor c0 = Tensor.zeros(1, 2, 4);
            assertThrows(IllegalArgumentException.class, () -> lstm.forward(x, h0, null));
            assertThrows(IllegalArgumentException.class, () -> lstm.forward(x, null, c0));
            assertThrows(RuntimeException.class, () -> lstm.forward(Tensor.randn(3)));
            assertThrows(RuntimeException.class, () -> lstm.forward(Tensor.randn(1, 2, 3, 3)));
            assertThrows(RuntimeException.class, () -> lstm.forward(Tensor.randn(4, 3), h0, c0));
            assertThrows(IllegalArgumentException.class, () -> lstm.weightIh(-1));
            assertThrows(IllegalArgumentException.class, () -> lstm.weightIh(1));
            assertThrows(IllegalArgumentException.class, () -> lstm.weightIh(0, true));
        }

        // Multi-layer dropout: eval is deterministic, train is stochastic
        try (var scope = scoped();
             var dropLstm = Layer.lstm(LSTMLayer.options(6, 12).numLayers(2).dropout(0.5).batchFirst(true))) {
            Tensor x = Tensor.randn(4, 8, 6);
            dropLstm.eval();
            float[] e1 = toFloatArray(dropLstm.forward(x));
            float[] e2 = toFloatArray(dropLstm.forward(x));
            assertClose(e1, e2, 0.0f, "LSTM eval mode deterministic");

            dropLstm.train();
            boolean anyDiff = false;
            float[] t1 = toFloatArray(dropLstm.forward(x));
            for (int trial = 0; trial < 5 && !anyDiff; trial++) {
                float[] t2 = toFloatArray(dropLstm.forward(x));
                for (int i = 0; i < t1.length; i++) {
                    if (Math.abs(t1[i] - t2[i]) > 1e-6f) {
                        anyDiff = true;
                        break;
                    }
                }
            }
            assertTrue(anyDiff, "LSTM train mode inter-layer dropout should introduce stochasticity");
        }

        // PackedSequence + projSize > 0
        try (var scope = scoped();
             var projLstm = Layer.lstm(LSTMLayer.options(4, 8).projSize(3).batchFirst(true))) {
            projLstm.eval();
            Tensor s0 = Tensor.randn(5, 4);
            Tensor s1 = Tensor.randn(2, 4);
            Tensor padded = PackedSequence.pad(java.util.List.of(s0, s1), true);
            Tensor lengths = Tensor.of(new long[]{5, 2}, 2);
            try (PackedSequence ps = PackedSequence.packPadded(padded, lengths, true, false);
                 LSTMLayer.PackedOutput out = projLstm.forward(ps)) {
                assertArrayEquals(new long[]{1, 2, 3}, out.hidden().shape());
                assertArrayEquals(new long[]{1, 2, 8}, out.cell().shape());
                assertArrayEquals(new long[]{7, 3}, out.output().data().shape());
            }
        }

        // Closed handle guard
        LSTMLayer closed = new LSTMLayer(3, 4);
        closed.close();
        closed.close(); // idempotent
        try (var scope = scoped()) {
            Tensor x = Tensor.randn(4, 2, 3);
            assertThrows(IllegalStateException.class, () -> closed.forward(x));
            assertThrows(IllegalStateException.class, closed::flattenParameters);
        }

        // Options dtype/device & AutoScope promoteToParent
        try (var scope = scoped();
             var lstm64 = Layer.lstm(LSTMLayer.options(2, 3).device(Device.CPU()).dtype(ScalarType.Double))) {
            assertEquals(ScalarType.Double, lstm64.weightIh(0).dtype());
            Tensor x64 = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), 3, 2);
            LSTMLayer.Output promoted;
            Tensor.push(new AutoScope());
            try {
                promoted = lstm64.forwardWithState(x64).promoteToParent();
            } finally {
                Tensor.pop();
            }
            assertArrayEquals(new long[]{3, 3}, promoted.output().shape());
            assertArrayEquals(new long[]{1, 3}, promoted.hidden().shape());
            assertArrayEquals(new long[]{1, 3}, promoted.cell().shape());
        }
    }
}
