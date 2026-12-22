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
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, numerical parity, causal invariance, streaming {@code step()},
 * autograd, and lifecycle tests for {@link Conv1dLayer}.
 */
public class Conv1dLayerTest {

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

    /**
     * Pure-Java reference 1D cross-correlation matching {@code torch.nn.Conv1d}
     * with arbitrary left/right zero padding, stride, dilation, and groups.
     */
    private static double[] referenceConv1d(
            float[] x, int N, int Cin, int Lin,
            float[] w, float[] bias,
            int Cout, int K, int stride, int padLeft, int padRight, int dilation, int groups) {
        int Lout = (Lin + padLeft + padRight - dilation * (K - 1) - 1) / stride + 1;
        int cinPerGroup = Cin / groups;
        int coutPerGroup = Cout / groups;
        double[] y = new double[N * Cout * Lout];
        for (int n = 0; n < N; n++) {
            for (int oc = 0; oc < Cout; oc++) {
                int g = oc / coutPerGroup;
                int icStart = g * cinPerGroup;
                double b = bias != null ? bias[oc] : 0.0;
                for (int o = 0; o < Lout; o++) {
                    double sum = b;
                    int base = o * stride - padLeft;
                    for (int icOff = 0; icOff < cinPerGroup; icOff++) {
                        int ic = icStart + icOff;
                        for (int k = 0; k < K; k++) {
                            int pos = base + k * dilation;
                            if (pos >= 0 && pos < Lin) {
                                double xv = x[(n * Cin + ic) * Lin + pos];
                                double wv = w[(oc * cinPerGroup + icOff) * K + k];
                                sum += xv * wv;
                            }
                        }
                    }
                    y[(n * Cout + oc) * Lout + o] = sum;
                }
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

    private static void assertClose(float[] expected, float[] actual, float tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    // -----------------------------------------------------------------------
    // 1. Standard Conv1d parity (stride, padding, dilation, groups, 2D unbatched)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenStandardConv1dWhenForwardThenMatchesReferenceCrossCorrelation() {
        try (var scope = scoped();
             var conv = Layer.conv1d(4, 6, 3, 2, 1, 2, 2, true, "zeros")) {
            assertEquals(4, conv.inChannels());
            assertEquals(6, conv.outChannels());
            assertEquals(3, conv.kernelSize());
            assertEquals(2, conv.stride());
            assertEquals(1, conv.padding());
            assertEquals(2, conv.dilation());
            assertEquals(2, conv.groups());
            assertTrue(conv.hasBias());
            assertFalse(conv.isCausal());

            Tensor x = Tensor.randn(2, 4, 11);
            Tensor y = conv.forward(x);
            // Lout = floor((11 + 2 - 2*2 - 1)/2 + 1) = floor(8/2 + 1) = 5
            assertArrayEquals(new long[]{2, 6, 5}, y.shape());

            double[] ref = referenceConv1d(
                    toFloatArray(x), 2, 4, 11,
                    toFloatArray(conv.weight()), toFloatArray(conv.bias()),
                    6, 3, 2, 1, 1, 2, 2);
            assertClose(ref, toFloatArray(y), 1e-5, "grouped dilated Conv1d");

            // Unbatched 2D input [C_in, L]
            Tensor x2d = x.narrow(0, 0, 1).squeeze(0).contiguous();
            Tensor y2d = conv.forward(x2d);
            assertArrayEquals(new long[]{6, 5}, y2d.shape());
            assertClose(toFloatArray(y.narrow(0, 0, 1).squeeze(0)), toFloatArray(y2d), 1e-5f, "2D Conv1d");
        }
    }

    @Test
    public void testGivenSymbolicSameAndValidPaddingWhenForwardThenPreservesLengthForOddAndEvenKernels() {
        try (var scope = scoped();
             var sameOdd = new Conv1dLayer(3, 4, 3, 1, "same", 1, 1, true, "zeros");
             var sameEven = new Conv1dLayer(3, 4, 4, 1, "same", 1, 1, false, "zeros");
             var valid = new Conv1dLayer(3, 4, 4, 1, "valid", 1, 1, true, "zeros")) {
            assertNull(sameEven.bias());
            Tensor x = Tensor.randn(2, 3, 9);

            Tensor yOdd = sameOdd.forward(x);
            assertArrayEquals(new long[]{2, 4, 9}, yOdd.shape());
            double[] refOdd = referenceConv1d(
                    toFloatArray(x), 2, 3, 9,
                    toFloatArray(sameOdd.weight()), toFloatArray(sameOdd.bias()),
                    4, 3, 1, 1, 1, 1, 1);
            assertClose(refOdd, toFloatArray(yOdd), 1e-5, "same odd kernel");

            Tensor yEven = sameEven.forward(x);
            assertArrayEquals(new long[]{2, 4, 9}, yEven.shape());
            double[] refEven = referenceConv1d(
                    toFloatArray(x), 2, 3, 9,
                    toFloatArray(sameEven.weight()), null,
                    4, 4, 1, 1, 2, 1, 1);
            assertClose(refEven, toFloatArray(yEven), 1e-5, "same even kernel");

            Tensor yValid = valid.forward(x);
            assertArrayEquals(new long[]{2, 4, 6}, yValid.shape());
        }
    }

    @Test
    public void testGivenPaddingModesWhenForwardThenSucceedsForAllSupportedModes() {
        try (var scope = scoped()) {
            Tensor x = Tensor.randn(2, 3, 8);
            for (String mode : new String[]{"zeros", "reflect", "replicate", "circular"}) {
                try (var conv = Layer.conv1d(3, 4, 3, 1, 1, 1, 1, true, mode)) {
                    Tensor y = conv.forward(x);
                    assertArrayEquals(new long[]{2, 4, 8}, y.shape());
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // 2. Causal Conv1d strict future-invariance & streaming step() parity
    // -----------------------------------------------------------------------

    @Test
    public void testGivenCausalConv1dWhenFutureTokensMutatedThenPastOutputsAreBitIdentical() {
        try (var scope = scoped();
             var convD1 = Layer.causalConv1d(4, 4, 4, 1, 4, true);
             var convD2 = Layer.causalConv1d(4, 6, 3, 2, 1, true)) {
            assertTrue(convD1.isCausal());
            assertTrue(convD2.isCausal());

            int N = 2, C = 4, L = 10, split = 5;
            Tensor xA = Tensor.randn(N, C, L);
            // Mutate timesteps [split..L)
            Tensor prefix = xA.narrow(2, 0, split);
            Tensor suffixMutated = Tensor.randn(N, C, L - split).add(100.0);
            Tensor xB = Tensor.cat(2, prefix, suffixMutated);

            Tensor yA1 = convD1.forward(xA);
            Tensor yB1 = convD1.forward(xB);
            assertArrayEquals(new long[]{N, 4, L}, yA1.shape());
            assertClose(
                    toFloatArray(yA1.narrow(2, 0, split)),
                    toFloatArray(yB1.narrow(2, 0, split)),
                    0.0f, "causal d=1 strict future invariance");

            Tensor yA2 = convD2.forward(xA);
            Tensor yB2 = convD2.forward(xB);
            assertArrayEquals(new long[]{N, 6, L}, yA2.shape());
            assertClose(
                    toFloatArray(yA2.narrow(2, 0, split)),
                    toFloatArray(yB2.narrow(2, 0, split)),
                    0.0f, "causal d=2 strict future invariance");

            // Reference check for causal d=2 (leftPad = (3-1)*2 = 4, rightPad = 0)
            double[] ref = referenceConv1d(
                    toFloatArray(xA), N, C, L,
                    toFloatArray(convD2.weight()), toFloatArray(convD2.bias()),
                    6, 3, 1, 4, 0, 2, 1);
            assertClose(ref, toFloatArray(yA2), 1e-5, "causal d=2 reference");
        }
    }

    @Test
    public void testGivenCausalConv1dWhenStreamingStepTokenByTokenThenMatchesBatchForwardAndDoesNotMutateState() {
        try (var scope = scoped();
             var conv = Layer.causalConv1d(4, 4, 4, 1, 4, true)) {
            int N = 2, C = 4, L = 9;
            Tensor x = Tensor.randn(N, C, L);
            Tensor batchOut = conv.forward(x);

            Tensor[] stepOuts = new Tensor[L];
            Tensor state = null;
            for (int t = 0; t < L; t++) {
                Tensor xt = x.narrow(2, t, 1).contiguous();
                float[] stateBefore = state != null ? toFloatArray(state) : null;

                Conv1dLayer.StepOutput so;
                Tensor.push(new AutoScope());
                try {
                    so = conv.step(xt, state).promoteToParent();
                } finally {
                    Tensor.pop();
                }
                if (stateBefore != null) {
                    assertClose(stateBefore, toFloatArray(state), 0.0f, "convState must not be mutated at t=" + t);
                }
                assertArrayEquals(new long[]{N, C, 1}, so.output().shape());
                assertArrayEquals(new long[]{N, C, 3}, so.nextState().shape());
                stepOuts[t] = so.output();
                state = so.nextState();
            }

            Tensor streamed = Tensor.cat(2, stepOuts);
            assertClose(toFloatArray(batchOut), toFloatArray(streamed), 1e-5f, "streaming step vs batch causal");
        }
    }

    @Test
    public void testGivenKernel1CausalConvWhenSteppingThenHandlesZeroLengthState() {
        try (var scope = scoped();
             var conv = Layer.conv1d(3, 5, 1, true)) {
            Tensor x = Tensor.randn(2, 3, 4);
            Tensor batchOut = conv.forward(x);
            Tensor[] outs = new Tensor[4];
            Tensor state = null;
            for (int t = 0; t < 4; t++) {
                try (Conv1dLayer.StepOutput so = conv.step(x.narrow(2, t, 1).contiguous(), state)) {
                    assertArrayEquals(new long[]{2, 3, 0}, so.nextState().shape());
                    outs[t] = so.output().copy();
                    state = so.nextState().copy();
                }
            }
            assertClose(toFloatArray(batchOut), toFloatArray(Tensor.cat(2, outs)), 1e-5f, "kernel=1 step");
        }
    }

    // -----------------------------------------------------------------------
    // 3. Autograd, training, loadStateDict & validation
    // -----------------------------------------------------------------------

    @Test
    public void testGivenCausalConv1dWhenTrainedAndSteppedWithAutogradThenGradsFlowAndLossDrops() {
        try (var scope = scoped();
             var conv = Layer.causalConv1d(4, 4, 4, 1, 4, true)) {
            // Autograd through causal forward(x) (verifying grad flows through explicit left-pad)
            Tensor xFwd = Tensor.randn(2, 4, 6).setRequireGrad(true);
            conv.forward(xFwd).sum().backward();
            assertTrue(xFwd.grad().isPresent(), "x.grad() must be populated through causal Conv1d forward");

            // Streaming step() in ScalarType.Double
            try (var conv64 = Layer.causalConv1d(3, 3, 4, 1, 3, true)) {
                conv64.to(Device.CPU(), ScalarType.Double);
                Tensor x64 = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), 2, 3, 5);
                Tensor batch64 = conv64.forward(x64);
                Tensor st = null;
                Tensor[] ys = new Tensor[5];
                for (int t = 0; t < 5; t++) {
                    Conv1dLayer.StepOutput so = conv64.step(x64.narrow(2, t, 1), st);
                    ys[t] = so.output();
                    st = so.nextState();
                }
                Tensor stepped64 = Tensor.cat(2, ys);
                double[] bArr = batch64.contiguous().doubleArray();
                double[] sArr = stepped64.contiguous().doubleArray();
                assertEquals(bArr.length, sArr.length);
                for (int i = 0; i < bArr.length; i++) {
                    assertEquals(bArr[i], sArr[i], 1e-12, "Double step vs batch at " + i);
                }
            }

            // Autograd through step()
            Tensor xStep = Tensor.randn(2, 4, 1).setRequireGrad(true);
            Tensor s0 = Tensor.randn(2, 4, 3).setRequireGrad(true);
            try (Conv1dLayer.StepOutput so = conv.step(xStep, s0)) {
                so.output().sum().add(so.nextState().sum()).backward();
            }
            assertTrue(xStep.grad().isPresent());
            assertTrue(s0.grad().isPresent());
            assertTrue(conv.weight().grad().isPresent());
            assertTrue(conv.bias().grad().isPresent());

            // Training loop in SequentialBlock (realizable target: 2 * x + 0.5)
            SequentialBlock net = new SequentialBlock(conv);
            Tensor x = Tensor.randn(3, 4, 8);
            Tensor target = x.mul(2.0).add(0.5);
            Optimizer opt = Optimizer.adam(net, 0.1).build();
            float initialLoss = Loss.mse().apply(net.forward(x), target).floatValue();
            float finalLoss = initialLoss;
            for (int i = 0; i < 60; i++) {
                opt.zeroGrad();
                Tensor loss = Loss.mse().apply(net.forward(x), target);
                finalLoss = loss.floatValue();
                loss.backward();
                opt.step();
            }
            assertTrue(finalLoss < initialLoss * 0.1f,
                    "Conv1d loss should decrease: initial=" + initialLoss + ", final=" + finalLoss);

            // loadStateDict round-trip
            try (var copy = Layer.causalConv1d(4, 4, 4, 1, 4, true)) {
                copy.loadStateDict(Map.of(
                        "weight", conv.weight().detach(),
                        "bias", conv.bias().detach()), true);
                assertClose(toFloatArray(conv.forward(x)), toFloatArray(copy.forward(x)), 1e-6f, "loadStateDict parity");
            }
        }
    }

    @Test
    public void testGivenInvalidConfigOrClosedLayerWhenCalledThenThrowsCleanly() {
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(0, 4, 3));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 0, 3));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 4, 0));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 4, 3, 1, -1, 1, 1, true, "zeros"));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 6, 3, 1, 0, 1, 3, true, "zeros"));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 4, 3, 2, "same", 1, 1, true, "zeros"));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 4, 4, 1, "same", 1, 1, true, "reflect"));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 4, 3, 1, "bad", 1, 1, true, "zeros"));
        assertThrows(IllegalArgumentException.class, () -> new Conv1dLayer(4, 4, 3, 1, 0, 1, 1, true, "bad"));

        try (var scope = scoped();
             var nonCausal = Layer.conv1d(4, 4, 3);
             var dilatedCausal = Layer.causalConv1d(4, 4, 3, 2, 1, true);
             var causal = Layer.causalConv1d(4, 4, 3, 1, 1, true)) {
            Tensor x1 = Tensor.randn(2, 4, 1);
            assertThrows(IllegalStateException.class, () -> nonCausal.step(x1, null));
            assertThrows(IllegalStateException.class, () -> dilatedCausal.step(x1, null));
            assertThrows(IllegalArgumentException.class, () -> causal.step(Tensor.randn(2, 4, 2), null));
            assertThrows(IllegalArgumentException.class, () -> causal.step(x1, Tensor.zeros(2, 4, 5)));
        }

        Conv1dLayer closed = new Conv1dLayer(3, 3, 3);
        closed.close();
        try (var scope = scoped()) {
            assertThrows(IllegalStateException.class, () -> closed.forward(Tensor.randn(1, 3, 5)));
        }
    }
}
