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

import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.CUDA;
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Device;
import smile.deep.tensor.Index;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, variable-length bidirectional parity, autograd, and CUDA tests for
 * {@link PackedSequence} and {@link GRULayer#forward(PackedSequence, Tensor)}.
 */
public class PackedSequenceTest {

    private static float[] toFloatArray(Tensor t) {
        if (t.device().isCPU()) {
            try (Tensor cont = t.contiguous();
                 Tensor copy = cont.copy()) {
                return copy.floatArray();
            }
        }
        try (Tensor cpu = t.to(Device.CPU());
             Tensor cont = cpu.contiguous();
             Tensor copy = cont.copy()) {
            return copy.floatArray();
        }
    }

    private static long[] toLongArray(Tensor t) {
        if (t.device().isCPU()) {
            try (Tensor cont = t.contiguous();
                 Tensor copy = cont.copy()) {
                return copy.longArray();
            }
        }
        try (Tensor cpu = t.to(Device.CPU());
             Tensor cont = cpu.contiguous();
             Tensor copy = cont.copy()) {
            return copy.longArray();
        }
    }

    private static double maxAbsDiff(float[] a, float[] b) {
        assertEquals(a.length, b.length, "Array lengths differ");
        double max = 0.0;
        for (int i = 0; i < a.length; i++) {
            double d = Math.abs(a[i] - b[i]);
            if (d > max) max = d;
        }
        return max;
    }

    // -----------------------------------------------------------------------
    // 1. Pack / Pad roundtrip (sorted & unsorted, batchFirst & seqFirst)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenSortedPaddedBatchWhenPackAndPadPackedThenRoundtripsExactly() {
        // Given: batchFirst=true, N=3, L_max=4, H=2, sorted lengths [4, 2, 1]
        long[] lengths = {4, 2, 1};
        float[] raw = {
                // seq 0 (len 4)
                1, 2, 3, 4, 5, 6, 7, 8,
                // seq 1 (len 2, 2 padded steps)
                9, 10, 11, 12, 99, 99, 99, 99,
                // seq 2 (len 1, 3 padded steps)
                13, 14, 88, 88, 88, 88, 88, 88
        };

        try (Tensor padded = Tensor.of(raw, 3, 4, 2);
             PackedSequence ps = PackedSequence.packPadded(padded, lengths, true, true);
             Tensor data = ps.data();
             Tensor batchSizes = ps.batchSizes()) {

            // Then: packed metadata
            assertArrayEquals(new long[]{7, 2}, data.shape());
            assertArrayEquals(new long[]{3, 2, 1, 1}, toLongArray(batchSizes));
            assertNull(ps.sortedIndices());
            assertNull(ps.unsortedIndices());

            // When: padPacked with custom paddingValue and totalLength=5
            try (var res = ps.padPacked(true, -1.0, 5)) {
                assertArrayEquals(new long[]{3, 5, 2}, res.output().shape());
                assertArrayEquals(lengths, toLongArray(res.lengths()));

                float[] out = toFloatArray(res.output());
                // Check valid positions match original and padded positions equal -1.0
                for (int n = 0; n < 3; n++) {
                    for (int t = 0; t < 5; t++) {
                        for (int f = 0; f < 2; f++) {
                            float actual = out[(n * 5 + t) * 2 + f];
                            if (t < lengths[n]) {
                                float expected = raw[(n * 4 + t) * 2 + f];
                                assertEquals(expected, actual, 1e-6f);
                            } else {
                                assertEquals(-1.0f, actual, 1e-6f);
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testGivenUnsortedPaddedBatchWhenPackWithEnforceSortedFalseThenRestoresOriginalOrder() {
        // Given: seqFirst (L=5, N=3, H=2) with unsorted lengths [2, 5, 3]
        long[] lengths = {2, 5, 3};
        try (Tensor s0 = Tensor.randn(2, 2);
             Tensor s1 = Tensor.randn(5, 2);
             Tensor s2 = Tensor.randn(3, 2);
             Tensor lenTensor = Tensor.of(lengths);
             Tensor paddedSeqFirst = PackedSequence.pad(List.of(s0, s1, s2), false, 0.0, "right");
             PackedSequence ps = PackedSequence.packPadded(paddedSeqFirst, lenTensor, false, false);
             Tensor data = ps.data();
             Tensor batchSizes = ps.batchSizes();
             Tensor sortedIdx = ps.sortedIndices();
             Tensor unsortedIdx = ps.unsortedIndices()) {

            // Then
            assertArrayEquals(new long[]{10, 2}, data.shape());
            // Sorted lengths [5, 3, 2] -> batchSizes = [3, 3, 2, 1, 1]
            assertArrayEquals(new long[]{3, 3, 2, 1, 1}, toLongArray(batchSizes));
            assertNotNull(sortedIdx);
            assertNotNull(unsortedIdx);
            assertArrayEquals(new long[]{1, 2, 0}, toLongArray(sortedIdx));

            // When: unpack to batchFirst=false
            try (var unpacked = ps.padPacked(false)) {
                assertArrayEquals(new long[]{5, 3, 2}, unpacked.output().shape());
                assertArrayEquals(lengths, toLongArray(unpacked.lengths()));
                assertEquals(0.0, maxAbsDiff(toFloatArray(paddedSeqFirst), toFloatArray(unpacked.output())));
            }
        }
    }

    @Test
    public void testGivenVariableLengthListWhenPadLeftAndRightThenPaddingSideIsRespected() {
        // Given
        try (Tensor a = Tensor.of(new float[]{1, 2, 3}, 3, 1);
             Tensor b = Tensor.of(new float[]{4}, 1, 1);
             Tensor rightPad = PackedSequence.pad(List.of(a, b), true, -5.0, "right");
             Tensor leftPad = PackedSequence.pad(List.of(a, b), true, -5.0, "left");
             Tensor defaultPad = PackedSequence.pad(List.of(a, b), true)) {

            // Then
            assertArrayEquals(new long[]{2, 3, 1}, rightPad.shape());
            assertArrayEquals(new long[]{2, 3, 1}, leftPad.shape());
            assertArrayEquals(new float[]{1, 2, 3, 4, -5, -5}, toFloatArray(rightPad), 1e-6f);
            assertArrayEquals(new float[]{1, 2, 3, -5, -5, 4}, toFloatArray(leftPad), 1e-6f);
            assertArrayEquals(new float[]{1, 2, 3, 4, 0, 0}, toFloatArray(defaultPad), 1e-6f);
        }
    }

    // -----------------------------------------------------------------------
    // 2. Unidirectional & Bidirectional Packed GRU vs Per-Sequence Unbatched
    // -----------------------------------------------------------------------

    @Test
    public void testGivenUnidirectionalMultiLayerGruWhenForwardPackedUnsortedThenMatchesUnbatchedRuns() {
        // Given
        int Hin = 4, H = 6, numLayers = 2;
        int[] lengths = {2, 5, 3};
        int N = lengths.length;

        try (GRULayer gru = Layer.gru(GRULayer.options(Hin, H).numLayers(numLayers).batchFirst(true));
             Tensor s0 = Tensor.randn(lengths[0], Hin);
             Tensor s1 = Tensor.randn(lengths[1], Hin);
             Tensor s2 = Tensor.randn(lengths[2], Hin);
             Tensor h0 = Tensor.randn(numLayers, N, H);
             PackedSequence packed = PackedSequence.pack(List.of(s0, s1, s2), false)) {
            gru.eval();
            List<Tensor> seqs = List.of(s0, s1, s2);

            // When
            try (var packedRes = gru.forward(packed, h0);
                 var unpacked = packedRes.output().padPacked(true, -7.0, 0)) {

                assertArrayEquals(new long[]{N, 5, H}, unpacked.output().shape());
                assertArrayEquals(new long[]{numLayers, N, H}, packedRes.hidden().shape());

                // Then: compare each sequence's non-padding outputs & final hidden state
                for (int i = 0; i < N; i++) {
                    try (Index idxBatch = Index.of(i);
                         Index idxLen = Index.slice(0, lengths[i]);
                         Tensor h0i = h0.get(Index.Colon, idxBatch);
                         var singleRes = gru.forward(seqs.get(i), h0i);
                         Tensor packedOutI = unpacked.output().get(idxBatch, idxLen);
                         Tensor packedHnI = packedRes.hidden().get(Index.Colon, idxBatch)) {

                        assertTrue(maxAbsDiff(toFloatArray(singleRes.output()), toFloatArray(packedOutI)) < 1e-5,
                                "Output mismatch for sequence " + i);
                        assertTrue(maxAbsDiff(toFloatArray(singleRes.hidden()), toFloatArray(packedHnI)) < 1e-5,
                                "Hidden state mismatch for sequence " + i);
                    }
                }
            }
        }
    }

    @Test
    public void testGivenBidirectionalMultiLayerGruWhenForwardPackedUnsortedThenMatchesUnbatchedRuns() {
        // Given: unsorted lengths including L=1; bidirectional reverse pass MUST skip padding
        int Hin = 5, H = 7, numLayers = 2;
        int[] lengths = {3, 6, 1, 4};
        int N = lengths.length;
        int D = 2;

        try (GRULayer gru = Layer.gru(GRULayer.options(Hin, H)
                     .numLayers(numLayers)
                     .bidirectional(true)
                     .batchFirst(false));
             Tensor s0 = Tensor.randn(lengths[0], Hin);
             Tensor s1 = Tensor.randn(lengths[1], Hin);
             Tensor s2 = Tensor.randn(lengths[2], Hin);
             Tensor s3 = Tensor.randn(lengths[3], Hin);
             Tensor h0 = Tensor.randn(D * numLayers, N, H);
             PackedSequence packed = PackedSequence.pack(List.of(s0, s1, s2, s3), false)) {
            gru.eval();
            List<Tensor> seqs = List.of(s0, s1, s2, s3);

            // When
            try (var packedRes = gru.forward(packed, h0);
                 var unpacked = packedRes.output().padPacked(true, -99.0, 0)) {

                assertArrayEquals(new long[]{N, 6, D * H}, unpacked.output().shape());
                assertArrayEquals(new long[]{D * numLayers, N, H}, packedRes.hidden().shape());

                // Then: exact parity with individual unbatched bidirectional runs
                for (int i = 0; i < N; i++) {
                    try (Index idxBatch = Index.of(i);
                         Index idxLen = Index.slice(0, lengths[i]);
                         Tensor h0i = h0.get(Index.Colon, idxBatch);
                         var singleRes = gru.forward(seqs.get(i), h0i);
                         Tensor packedOutI = unpacked.output().get(idxBatch, idxLen);
                         Tensor packedHnI = packedRes.hidden().get(Index.Colon, idxBatch)) {

                        double outDiff = maxAbsDiff(toFloatArray(singleRes.output()), toFloatArray(packedOutI));
                        double hnDiff = maxAbsDiff(toFloatArray(singleRes.hidden()), toFloatArray(packedHnI));
                        assertTrue(outDiff < 1e-5, "Bidirectional output mismatch for seq " + i + ": " + outDiff);
                        assertTrue(hnDiff < 1e-5, "Bidirectional hidden mismatch for seq " + i + ": " + hnDiff);
                    }
                    // Verify padded tail equals paddingValue (-99.0)
                    if (lengths[i] < 6) {
                        try (Index idxBatch = Index.of(i);
                             Index idxPad = Index.slice(lengths[i], 6);
                             Tensor padSlice = unpacked.output().get(idxBatch, idxPad)) {
                            for (float v : toFloatArray(padSlice)) {
                                assertEquals(-99.0f, v, 1e-6f);
                            }
                        }
                    }
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // 3. Autograd / BPTT through PackedSequence
    // -----------------------------------------------------------------------

    private static final class PackedClassifier extends LayerBlock {
        final GRULayer gru;
        final LinearLayer head;

        PackedClassifier(int inputSize, int hiddenSize) {
            super("PackedClassifier");
            this.gru = new GRULayer(GRULayer.options(inputSize, hiddenSize).bidirectional(true));
            this.head = new LinearLayer(2 * hiddenSize, 1);
            add("gru", gru);
            add("head", head);
        }

        @Override
        public Tensor forward(Tensor input) {
            return head.forward(gru.forward(input));
        }

        Tensor forwardPacked(PackedSequence input) {
            try (var res = gru.forward(input);
                 Tensor data = res.output().data()) {
                return head.forward(data);
            }
        }
    }

    @org.junit.jupiter.api.RepeatedTest(40)
    public void testGivenPackedBidirectionalGruWhenTrainedWithAdamThenLossDecreases() {
        // Given: variable-length packed sequences, predict zero target on packed data steps
        PackedClassifier net = new PackedClassifier(3, 6);
        Model model = new Model(net);
        Optimizer optimizer = Optimizer.adam(model.net(), 0.05).build();
        Loss mse = Loss.mse();

        try (Tensor s0 = Tensor.randn(4, 3);
             Tensor s1 = Tensor.randn(2, 3);
             Tensor s2 = Tensor.randn(5, 3);
             PackedSequence packed = PackedSequence.pack(List.of(s0, s1, s2), false);
             Tensor target = Tensor.zeros(11, 1)) {

            float firstLoss = Float.NaN;
            float lastLoss = Float.NaN;

            // When
            for (int step = 0; step < 40; step++) {
                optimizer.zeroGrad();
                try (Tensor pred = net.forwardPacked(packed);
                     Tensor loss = mse.apply(pred, target)) {
                    float val = loss.floatValue();
                    if (step == 0) firstLoss = val;
                    lastLoss = val;
                    loss.backward();
                    optimizer.step();
                }
            }

            // Then
            assertTrue(lastLoss < firstLoss * 0.25f,
                    "Expected packed BPTT loss reduction; first=" + firstLoss + ", last=" + lastLoss);
        }
    }

    // -----------------------------------------------------------------------
    // 4. Device / Dtype transfer, Validation, AutoScope & Closed Lifecycle
    // -----------------------------------------------------------------------

    @Test
    public void testGivenPackedSequenceWhenCastToDoubleThenDataIsDoubleAndBatchSizesStayCpuInt64() {
        // Given
        try (Tensor s0 = Tensor.randn(2, 3);
             Tensor s1 = Tensor.randn(4, 3);
             PackedSequence ps = PackedSequence.pack(List.of(s0, s1), false);
             PackedSequence psDouble = ps.to(Device.CPU(), ScalarType.Double);
             PackedSequence psCpu = psDouble.to(Device.CPU());
             Tensor data = psCpu.data();
             Tensor bs = psCpu.batchSizes();
             Tensor sorted = psCpu.sortedIndices()) {

            // Then
            assertEquals(ScalarType.Double, data.dtype());
            assertTrue(bs.device().isCPU());
            assertEquals(ScalarType.Int64, bs.dtype());
            assertNotNull(sorted);
            assertEquals(ScalarType.Int64, sorted.dtype());

            // Verify invalid CUDA device fails cleanly
            assertThrows(RuntimeException.class, () -> ps.to(Device.CUDA((byte) 99)));
        }
    }

    @Test
    public void testGivenInvalidPackedSequenceArgsOrClosedStateWhenInvokedThenThrows() {
        // Validation errors
        try (Tensor x = Tensor.randn(3, 2, 4);
             Tensor s0 = Tensor.randn(2, 4);
             Tensor s1 = Tensor.randn(4, 4);
             GRULayer gru = Layer.gru(4, 5)) {

            assertThrows(NullPointerException.class, () -> gru.forward((PackedSequence) null));
            assertThrows(NullPointerException.class, () -> gru.forward((PackedSequence) null, null));
            assertThrows(IllegalArgumentException.class,
                    () -> PackedSequence.packPadded(x, new long[0], false, true));
            assertThrows(IllegalArgumentException.class,
                    () -> PackedSequence.pack(List.of(), true));
            assertThrows(IllegalArgumentException.class,
                    () -> PackedSequence.pad(List.of(), true, 0.0, "right"));
            assertThrows(IllegalArgumentException.class,
                    () -> PackedSequence.pad(List.of(s0, s1), true, 0.0, "center"));
            // Unsorted lengths with enforceSorted=true
            assertThrows(RuntimeException.class,
                    () -> PackedSequence.pack(List.of(s0, s1), true));

            try (PackedSequence ps = PackedSequence.pack(List.of(s0, s1), false);
                 Tensor h02d = Tensor.randn(1, 5)) {
                assertThrows(IllegalArgumentException.class, () -> ps.padPacked(true, 0.0, -1));
                // totalLength smaller than max seq length (4)
                assertThrows(RuntimeException.class, () -> ps.padPacked(true, 0.0, 2));
                // 2D h0 rejected for PackedSequence input
                assertThrows(RuntimeException.class, () -> gru.forward(ps, h02d));
            }
        }

        // Closed PackedSequence & closed GRULayer guards
        PackedSequence closedPs;
        try (Tensor s0 = Tensor.randn(3, 4);
             Tensor s1 = Tensor.randn(2, 4)) {
            closedPs = PackedSequence.pack(List.of(s0, s1), true);
        }
        closedPs.close();
        closedPs.close(); // idempotent
        assertEquals("PackedSequence(closed)", closedPs.toString());
        assertThrows(IllegalStateException.class, closedPs::data);
        assertThrows(IllegalStateException.class, closedPs::batchSizes);
        assertThrows(IllegalStateException.class, closedPs::sortedIndices);
        assertThrows(IllegalStateException.class, closedPs::unsortedIndices);
        assertThrows(IllegalStateException.class, () -> closedPs.padPacked(true));
        assertThrows(IllegalStateException.class, () -> closedPs.to(Device.CPU()));
        assertThrows(IllegalStateException.class, () -> closedPs.to(Device.CPU(), ScalarType.Double));

        try (GRULayer gru = Layer.gru(4, 5)) {
            assertThrows(IllegalStateException.class, () -> gru.forward(closedPs));
        }

        GRULayer closedGru = Layer.gru(4, 5);
        closedGru.close();
        try (Tensor s0 = Tensor.randn(3, 4);
             PackedSequence openPs = PackedSequence.pack(List.of(s0), true)) {
            assertThrows(IllegalStateException.class, () -> closedGru.forward(openPs));
        }
    }

    @Test
    public void testGivenPackedForwardInNestedAutoScopeWhenPromoteToParentThenSurvivesInnerScope() {
        int baselineDepth = Tensor.scopeDepth();

        try (GRULayer gru = Layer.gru(GRULayer.options(4, 6).bidirectional(true))) {
            AutoScope outer = new AutoScope();
            Tensor.push(outer);
            try {
                assertEquals(baselineDepth + 1, Tensor.scopeDepth());
                GRULayer.PackedOutput packedOut;
                PackedSequence.PaddedResult paddedRes;

                AutoScope inner = new AutoScope();
                Tensor.push(inner);
                try {
                    assertEquals(baselineDepth + 2, Tensor.scopeDepth());
                    Tensor s0 = Tensor.randn(3, 4);
                    Tensor s1 = Tensor.randn(2, 4);
                    try (PackedSequence ps = PackedSequence.pack(List.of(s0, s1), true)) {
                        packedOut = gru.forward(ps).promoteToParent();
                    }
                    paddedRes = packedOut.output().padPacked(true).promoteToParent();
                } finally {
                    Tensor.pop();
                }

                assertEquals(baselineDepth + 1, Tensor.scopeDepth());
                try (packedOut; paddedRes) {
                    assertArrayEquals(new long[]{2, 2, 6}, packedOut.hidden().shape());
                    assertArrayEquals(new long[]{2, 3, 12}, paddedRes.output().shape());
                    assertArrayEquals(new long[]{3, 2}, toLongArray(paddedRes.lengths()));
                    // Idempotent close checks
                    packedOut.close();
                    packedOut.close();
                    paddedRes.close();
                    paddedRes.close();
                }
            } finally {
                Tensor.pop();
            }
        }

        assertEquals(baselineDepth, Tensor.scopeDepth());
    }

    // -----------------------------------------------------------------------
    // 5. CUDA PackedSequence & Bidirectional GRU parity
    // -----------------------------------------------------------------------

    @Test
    @Tag("cuda")
    public void testGivenCudaDeviceWhenForwardPackedBidirectionalGruThenMatchesCpu() {
        Assumptions.assumeTrue(CUDA.isAvailable() && CUDA.deviceCount() > 0,
                "CUDA device not available");

        Device cuda = Device.CUDA((byte) 0);
        int Hin = 6, H = 8, numLayers = 2;

        try (GRULayer cpuGru = Layer.gru(GRULayer.options(Hin, H).numLayers(numLayers).bidirectional(true));
             GRULayer cudaGru = Layer.gru(GRULayer.options(Hin, H).numLayers(numLayers).bidirectional(true));
             Tensor s0 = Tensor.randn(2, Hin);
             Tensor s1 = Tensor.randn(5, Hin);
             Tensor s2 = Tensor.randn(3, Hin);
             Tensor h0Cpu = Tensor.randn(2 * numLayers, 3, H);
             PackedSequence psCpu = PackedSequence.pack(List.of(s0, s1, s2), false)) {

            cpuGru.eval();
            cudaGru.eval();
            // Copy weights CPU -> CUDA
            try (Tensor w0 = cpuGru.weightIh(0); Tensor w0r = cpuGru.weightIh(0, true);
                 Tensor wh0 = cpuGru.weightHh(0); Tensor wh0r = cpuGru.weightHh(0, true);
                 Tensor b0 = cpuGru.biasIh(0); Tensor b0r = cpuGru.biasIh(0, true);
                 Tensor bh0 = cpuGru.biasHh(0); Tensor bh0r = cpuGru.biasHh(0, true);
                 Tensor w1 = cpuGru.weightIh(1); Tensor w1r = cpuGru.weightIh(1, true);
                 Tensor wh1 = cpuGru.weightHh(1); Tensor wh1r = cpuGru.weightHh(1, true);
                 Tensor b1 = cpuGru.biasIh(1); Tensor b1r = cpuGru.biasIh(1, true);
                 Tensor bh1 = cpuGru.biasHh(1); Tensor bh1r = cpuGru.biasHh(1, true)) {
                cudaGru.loadStateDict(java.util.Map.ofEntries(
                        java.util.Map.entry("weight_ih_l0", w0),
                        java.util.Map.entry("weight_ih_l0_reverse", w0r),
                        java.util.Map.entry("weight_hh_l0", wh0),
                        java.util.Map.entry("weight_hh_l0_reverse", wh0r),
                        java.util.Map.entry("bias_ih_l0", b0),
                        java.util.Map.entry("bias_ih_l0_reverse", b0r),
                        java.util.Map.entry("bias_hh_l0", bh0),
                        java.util.Map.entry("bias_hh_l0_reverse", bh0r),
                        java.util.Map.entry("weight_ih_l1", w1),
                        java.util.Map.entry("weight_ih_l1_reverse", w1r),
                        java.util.Map.entry("weight_hh_l1", wh1),
                        java.util.Map.entry("weight_hh_l1_reverse", wh1r),
                        java.util.Map.entry("bias_ih_l1", b1),
                        java.util.Map.entry("bias_ih_l1_reverse", b1r),
                        java.util.Map.entry("bias_hh_l1", bh1),
                        java.util.Map.entry("bias_hh_l1_reverse", bh1r)
                ), true);
            }
            cudaGru.to(cuda);

            try (PackedSequence psCuda = psCpu.to(cuda);
                 Tensor h0Cuda = h0Cpu.to(cuda);
                 Tensor cudaData = psCuda.data();
                 Tensor cudaBatchSizes = psCuda.batchSizes();
                 var cpuRes = cpuGru.forward(psCpu, h0Cpu);
                 var cudaRes = cudaGru.forward(psCuda, h0Cuda);
                 var cpuUnpacked = cpuRes.output().padPacked(true);
                 var cudaUnpacked = cudaRes.output().padPacked(true)) {

                assertTrue(cudaData.device().isCUDA());
                assertTrue(cudaBatchSizes.device().isCPU());
                assertTrue(cudaRes.hidden().device().isCUDA());
                // cuDNN computes FP32 at reduced precision; GRULayerTest compares FP64
                assertTrue(maxAbsDiff(toFloatArray(cpuUnpacked.output()), toFloatArray(cudaUnpacked.output())) < 1e-3);
                assertTrue(maxAbsDiff(toFloatArray(cpuRes.hidden()), toFloatArray(cudaRes.hidden())) < 1e-3);
            }
        }
    }
}
