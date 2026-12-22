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
 * Unit, chunkwise-WY vs sequential parity, GQA, causality, numerical stability,
 * autograd convergence, AutoScope hygiene, and CUDA eval fast-path tests for
 * {@link GatedDeltaNetLayer}.
 */
public class GatedDeltaNetLayerTest {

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
        try (Tensor c1 = t.contiguous();
             Tensor c2 = c1.copy()) {
            return c2.floatArray();
        }
    }

    private static double[] toDoubleArray(Tensor t) {
        try (Tensor c1 = t.contiguous();
             Tensor c2 = c1.copy()) {
            return c2.doubleArray();
        }
    }

    private static void assertClose(float[] expected, float[] actual, float tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    private static void assertClose(double[] expected, double[] actual, double tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    private static void assertAllFinite(float[] vals, String msg) {
        for (int i = 0; i < vals.length; i++) {
            assertTrue(Float.isFinite(vals[i]), msg + " non-finite at index " + i + ": " + vals[i]);
        }
    }

    /**
     * Runs {@code layer} token-by-token (L = 1 direct recurrence) and returns
     * {@code [concatenatedOutput, finalConvState, finalRecurrentState]}.
     */
    private static GatedDeltaNetLayer.Output runTokenByToken(
            GatedDeltaNetLayer layer, Tensor x, GatedDeltaNetLayer.State initState) {
        long seqLen = x.size(1);
        Tensor[] outs = new Tensor[(int) seqLen];
        GatedDeltaNetLayer.State state = initState;
        for (int t = 0; t < seqLen; t++) {
            Tensor xt = x.narrow(1, t, 1);
            GatedDeltaNetLayer.Output step = layer.forward(xt, state);
            outs[t] = step.output();
            state = step.state();
        }
        return new GatedDeltaNetLayer.Output(Tensor.cat(1, outs), state);
    }

    // -----------------------------------------------------------------------
    // 1. Chunkwise WY vs Token-by-Token Sequential Parity (FP64 & FP32)
    // -----------------------------------------------------------------------

    @Test
    public void testGivenVariousLengthsWhenChunkwiseWyVsTokenStepThenOutputsAndStatesMatchExactly() {
        try (var scope = scoped()) {
            // Small chunkSize=16 so L=7, 16, 37, 64, 100 test single-chunk, exact-multiple, and remainder padding
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(12, 4, 4)
                            .numKeyHeads(2)      // GQA head expansion (4 / 2 = 2)
                            .valueHeadDim(6)     // asymmetric Dv != Dk
                            .convKernel(4)
                            .chunkSize(16)
                            .dtype(ScalarType.Double));
            layer.eval();

            int[] lengths = {1, 7, 16, 37, 64, 100};
            for (int len : lengths) {
                Tensor x = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), 2, len, 12);
                GatedDeltaNetLayer.Output parallel = layer.forwardWithState(x);
                GatedDeltaNetLayer.Output seq = runTokenByToken(layer, x, null);

                assertArrayEquals(new long[]{2, len, 12}, parallel.output().shape());
                assertClose(toDoubleArray(seq.output()), toDoubleArray(parallel.output()), 1e-10,
                        "FP64 WY vs step output L=" + len);
                assertClose(toDoubleArray(seq.state().convState()), toDoubleArray(parallel.state().convState()), 1e-12,
                        "FP64 convState L=" + len);
                assertClose(toDoubleArray(seq.state().recurrentState()), toDoubleArray(parallel.state().recurrentState()), 1e-10,
                        "FP64 recurrentState L=" + len);
            }
        }
    }

    @Test
    public void testGivenNoShortConvAndNoQkL2NormWhenChunkwiseWyVsStepThenMatchesInFp32() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(16, 4, 8)
                            .useShortConv(false)
                            .qkL2Norm(false)
                            .chunkSize(16));
            layer.eval();
            assertFalse(layer.useShortConv());
            assertFalse(layer.qkL2Norm());

            Tensor x = Tensor.randn(2, 35, 16);
            GatedDeltaNetLayer.Output parallel = layer.forwardWithState(x);
            GatedDeltaNetLayer.Output seq = runTokenByToken(layer, x, null);

            assertNull(parallel.state().convState());
            assertClose(toFloatArray(seq.output()), toFloatArray(parallel.output()), 1e-4f,
                    "FP32 no-conv WY vs step");
            assertClose(toFloatArray(seq.state().recurrentState()), toFloatArray(parallel.state().recurrentState()), 1e-4f,
                    "FP32 no-conv final state");
        }
    }

    // -----------------------------------------------------------------------
    // 2. Multi-chunk State Continuity, Immutability, Causality & Layouts
    // -----------------------------------------------------------------------

    @Test
    public void testGivenSplitSequenceWhenChainingStateThenMatchesFullPassAndNeverMutatesState() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(12, 3, 4).convKernel(4).chunkSize(8));
            layer.eval();

            Tensor x = Tensor.randn(2, 25, 12);
            Tensor x1 = x.narrow(1, 0, 11);
            Tensor x2 = x.narrow(1, 11, 14);

            GatedDeltaNetLayer.State init = layer.initState(2);
            // Put non-zero values into initial state to verify non-zero state continuity
            GatedDeltaNetLayer.State nonZeroInit = new GatedDeltaNetLayer.State(
                    Tensor.randn(init.convState().shape()).mul(0.2),
                    Tensor.randn(init.recurrentState().shape()).mul(0.2));

            GatedDeltaNetLayer.Output full = layer.forward(x, nonZeroInit);

            GatedDeltaNetLayer.Output part1 = layer.forward(x1, nonZeroInit);
            float[] convSnap = toFloatArray(part1.state().convState());
            float[] recSnap = toFloatArray(part1.state().recurrentState());

            GatedDeltaNetLayer.Output part2 = layer.forward(x2, part1.state());

            // Caller's state1 must NEVER be mutated
            assertArrayEquals(convSnap, toFloatArray(part1.state().convState()), "convState mutated");
            assertArrayEquals(recSnap, toFloatArray(part1.state().recurrentState()), "recurrentState mutated");

            Tensor chainedOut = Tensor.cat(1, part1.output(), part2.output());
            assertClose(toFloatArray(full.output()), toFloatArray(chainedOut), 1e-4f, "chained output");
            assertClose(toFloatArray(full.state().convState()), toFloatArray(part2.state().convState()), 1e-5f, "chained convState");
            assertClose(toFloatArray(full.state().recurrentState()), toFloatArray(part2.state().recurrentState()), 1e-4f, "chained recState");
        }
    }

    @Test
    public void testGivenFutureTokenPerturbedWhenForwardThenPastOutputsAreUnchanged() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).convKernel(4).chunkSize(4));
            layer.eval();

            Tensor x = Tensor.randn(1, 12, 8);
            Tensor perturbed = Tensor.cat(1,
                    x.narrow(1, 0, 7),
                    x.narrow(1, 7, 5).add(10.0));

            Tensor y1 = layer.forward(x);
            Tensor y2 = layer.forward(perturbed);

            // Positions 0..6 must be identical regardless of perturbation at 7..11
            assertClose(toFloatArray(y1.narrow(1, 0, 7)), toFloatArray(y2.narrow(1, 0, 7)), 1e-5f,
                    "strict causality");
        }
    }

    @Test
    public void testGivenShortSeqAndKernel1AndCarriedStateGradWhenForwardBackwardThenCorrect() {
        try (var scope = scoped()) {
            // Short seqLen (L=2 < convKernel-1=3) matches token-by-token on both output and convState
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).convKernel(4).chunkSize(4));
            layer.eval();
            Tensor xShort = Tensor.randn(1, 2, 8);
            GatedDeltaNetLayer.Output batchShort = layer.forwardWithState(xShort);
            GatedDeltaNetLayer.Output stepShort = runTokenByToken(layer, xShort, null);
            assertClose(toFloatArray(stepShort.output()), toFloatArray(batchShort.output()), 1e-5f, "L=2 output");
            assertClose(toFloatArray(stepShort.state().convState()), toFloatArray(batchShort.state().convState()), 1e-6f, "L=2 convState");
            assertClose(toFloatArray(stepShort.state().recurrentState()), toFloatArray(batchShort.state().recurrentState()), 1e-5f, "L=2 recState");

            // Kernel=1 (zero-length convState)
            GatedDeltaNetLayer k1 = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).convKernel(1).chunkSize(4));
            GatedDeltaNetLayer.Output k1Out = k1.forwardWithState(Tensor.randn(2, 5, 8));
            assertEquals(0, k1Out.state().convState().size(2));

            // Autograd BPTT through L=1 step and initial recurrentState
            GatedDeltaNetLayer.State init = layer.initState(1);
            Tensor s0 = init.recurrentState().copy().setRequireGrad(true);
            Tensor x1 = Tensor.randn(1, 1, 8).setRequireGrad(true);
            GatedDeltaNetLayer.Output stepOut = layer.forward(x1, new GatedDeltaNetLayer.State(init.convState(), s0));
            stepOut.output().sum().add(stepOut.state().recurrentState().sum()).backward();
            assertTrue(x1.grad().isPresent());
            assertTrue(s0.grad().isPresent());
            assertAllFinite(toFloatArray(s0.grad().orElseThrow()), "L=1 carried state grad");
        }
    }

    @Test
    public void testGivenSeqFirstAndUnbatched2DWhenForwardThenMatchesBatchFirst() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).batchFirst(false).chunkSize(4));
            layer.eval();
            assertFalse(layer.isBatchFirst());

            Tensor xSeqFirst = Tensor.randn(9, 2, 8); // [L=9, N=2, D=8]
            Tensor ySeqFirst = layer.forward(xSeqFirst);
            assertArrayEquals(new long[]{9, 2, 8}, ySeqFirst.shape());

            // Unbatched 2D [L=9, D=8] matches batch element 0
            Tensor x2d = xSeqFirst.narrow(1, 0, 1).squeeze(1);
            GatedDeltaNetLayer.Output out2d = layer.forwardWithState(x2d);
            assertArrayEquals(new long[]{9, 8}, out2d.output().shape());
            assertClose(toFloatArray(ySeqFirst.narrow(1, 0, 1).squeeze(1)),
                    toFloatArray(out2d.output()), 1e-5f, "2D unbatched vs 3D slice 0");
        }
    }

    // -----------------------------------------------------------------------
    // 3. Long-Sequence Numerical Stability & Autograd Convergence
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLongSequenceAndExtremeGatesWhenForwardBackwardThenFiniteOutputsAndGrads() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).chunkSize(64));

            // Push dt_bias to extreme +/-20 so softplus and exp(G_i - G_j) stress overflow guards
            try (var noGrad = Tensor.noGradGuard();
                 Tensor dtBias = layer.parameter("dt_bias")) {
                dtBias.put_(Tensor.of(new float[]{-20.0f, 20.0f}, 2), Index.Colon);
            }

            Tensor x = Tensor.randn(1, 2048, 8).setRequireGrad(true);
            Tensor y = layer.forward(x);
            assertAllFinite(toFloatArray(y), "L=2048 extreme gate output");

            y.sum().backward();
            assertTrue(x.grad().isPresent());
            assertAllFinite(toFloatArray(x.grad().orElseThrow()), "L=2048 extreme gate input grad");
            try (Tensor aLog = layer.parameter("a_log");
                 Tensor dtBias = layer.parameter("dt_bias");
                 Tensor normW = layer.parameter("norm_weight")) {
                assertTrue(aLog.grad().isPresent());
                assertTrue(dtBias.grad().isPresent());
                assertTrue(normW.grad().isPresent());
                assertAllFinite(toFloatArray(aLog.grad().orElseThrow()), "a_log grad");
                assertAllFinite(toFloatArray(dtBias.grad().orElseThrow()), "dt_bias grad");
                assertAllFinite(toFloatArray(normW.grad().orElseThrow()), "norm_weight grad");
            }
        }
    }

    @Test
    public void testGivenGatedDeltaNetInSequentialBlockWhenTrainedWithAdamThenLossDropsSignificantly() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer gdn = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(12, 3, 4).chunkSize(8));
            SequentialBlock net = new SequentialBlock(
                    gdn,
                    Layer.layerNorm(12),
                    Layer.linear(12, 4)
            );
            Model model = new Model(net);
            Optimizer opt = Optimizer.adam(model.net(), 0.03).build();
            Loss mse = Loss.mse();

            float[] aLogBefore = toFloatArray(gdn.parameter("a_log"));
            Tensor x = Tensor.randn(4, 15, 12);
            Tensor target = Tensor.randn(4, 15, 4);

            float initialLoss = Float.NaN;
            float finalLoss = Float.NaN;
            for (int step = 0; step < 50; step++) {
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

            float[] aLogAfter = toFloatArray(gdn.parameter("a_log"));
            boolean changed = false;
            for (int i = 0; i < aLogBefore.length; i++) {
                if (Math.abs(aLogAfter[i] - aLogBefore[i]) > 1e-6f) {
                    changed = true;
                    break;
                }
            }
            assertTrue(changed, "a_log parameter must update during Adam training");
        }
    }

    // -----------------------------------------------------------------------
    // 4. AutoScope Hygiene & Validation
    // -----------------------------------------------------------------------

    @Test
    public void testGivenInvalidOptionsOrInputsWhenConstructedOrCalledThenThrowsCleanly() {
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(0, 2, 4));
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(8, 0, 4));
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(8, 2, 0));
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(
                GatedDeltaNetLayer.options(8, 4, 4).numKeyHeads(3)));
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(
                GatedDeltaNetLayer.options(8, 2, 4).convKernel(0)));
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(
                GatedDeltaNetLayer.options(8, 2, 4).chunkSize(0)));
        assertThrows(IllegalArgumentException.class, () -> Layer.gatedDeltaNet(
                GatedDeltaNetLayer.options(8, 2, 4).rmsNormEps(-1e-6)));

        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).useShortConv(false));
            assertThrows(IllegalArgumentException.class, () -> layer.initState(0));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(8)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(2, 4, 6)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.zeros(2, 0, 8)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.zeros(0, 8)));
            // Non-null convState when useShortConv=false
            GatedDeltaNetLayer.State badState = new GatedDeltaNetLayer.State(
                    Tensor.zeros(2, 24, 3), Tensor.zeros(2, 2, 4, 4));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(2, 4, 8), badState));
            assertThrows(NullPointerException.class, () -> layer.to((Device) null));
            assertSame(layer, layer.to(Device.CPU()));
        }
    }

    @Test
    public void testGivenNonContiguousStateWhenForwardThenMatchesContiguousStateWithoutMutation() {
        try (var scope = scoped()) {
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(8, 2, 4).convKernel(4).chunkSize(4));
            layer.eval();

            Tensor x = Tensor.randn(2, 5, 8);
            Tensor convOrig = Tensor.randn(2, 24, 3);
            Tensor recOrig = Tensor.randn(2, 2, 4, 4);

            // Create non-contiguous views with identical logical values via double transpose
            Tensor convNonContig = convOrig.transpose(1, 2).contiguous().transpose(1, 2);
            Tensor recNonContig = recOrig.transpose(2, 3).contiguous().transpose(2, 3);
            float[] convSnap = toFloatArray(convNonContig);
            float[] recSnap = toFloatArray(recNonContig);

            GatedDeltaNetLayer.Output outContig = layer.forward(x, new GatedDeltaNetLayer.State(convOrig, recOrig));
            GatedDeltaNetLayer.Output outNonContig = layer.forward(x, new GatedDeltaNetLayer.State(convNonContig, recNonContig));

            assertClose(toFloatArray(outContig.output()), toFloatArray(outNonContig.output()),
                    1e-5f, "non-contiguous state output parity");
            assertClose(toFloatArray(outContig.state().recurrentState()), toFloatArray(outNonContig.state().recurrentState()),
                    1e-5f, "non-contiguous state recurrent parity");
            assertClose(convSnap, toFloatArray(convNonContig), 0.0f, "non-contiguous convState unchanged");
            assertClose(recSnap, toFloatArray(recNonContig), 0.0f, "non-contiguous recState unchanged");
        }
    }

    @Test
    public void testGivenRepeatedForwardInAutoScopeThenScopeDepthRestoresCleanly() {
        int baseDepth = Tensor.scopeDepth();
        GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                GatedDeltaNetLayer.options(8, 2, 4).chunkSize(4));
        for (int i = 0; i < 25; i++) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor x = Tensor.randn(2, 10, 8);
                try (GatedDeltaNetLayer.Output out = layer.forwardWithState(x)) {
                    assertEquals(3, out.output().dim());
                }
            } finally {
                Tensor.pop();
            }
            assertEquals(baseDepth, Tensor.scopeDepth());
        }
    }

    // -----------------------------------------------------------------------
    // 5. CUDA Eval Fast-Path (Path B) vs Autograd Chunkwise WY (Path A) Parity
    // -----------------------------------------------------------------------

    @Test
    @Tag("cuda")
    public void testGivenCudaEvalWhenPathBRunsThenMatchesPathAChunkwiseWy() {
        Assumptions.assumeTrue(CUDA.isAvailable(), "CUDA not available");
        try (var scope = scoped()) {
            Device cuda = Device.CUDA();
            GatedDeltaNetLayer layer = Layer.gatedDeltaNet(
                    GatedDeltaNetLayer.options(16, 2, 8).convKernel(4).chunkSize(8).device(cuda));
            layer.eval();

            Tensor xGrad = Tensor.randn(new Tensor.Options().device(cuda), 2, 13, 16).setRequireGrad(true);
            Tensor xNoGrad = xGrad.detach().copy();

            // Path A (forced via requires_grad=true on input)
            GatedDeltaNetLayer.Output pathA = layer.forwardWithState(xGrad);
            // Path B (eval + no-grad + CUDA)
            GatedDeltaNetLayer.Output pathB = layer.forwardWithState(xNoGrad);

            assertClose(toFloatArray(pathA.output().to(Device.CPU())),
                    toFloatArray(pathB.output().to(Device.CPU())), 1e-4f, "CUDA Path A vs Path B output");
            assertClose(toFloatArray(pathA.state().recurrentState().to(Device.CPU())),
                    toFloatArray(pathB.state().recurrentState().to(Device.CPU())), 1e-4f, "CUDA Path A vs Path B state");

            // Non-contiguous prior state on CUDA must still match Path A without mutating caller state
            Tensor ncConv = pathA.state().convState().detach().transpose(1, 2).contiguous().transpose(1, 2);
            Tensor ncRec = pathA.state().recurrentState().detach().transpose(2, 3).contiguous().transpose(2, 3);
            float[] ncRecSnap = toFloatArray(ncRec.to(Device.CPU()));
            Tensor xNext = Tensor.randn(new Tensor.Options().device(cuda), 2, 5, 16);
            GatedDeltaNetLayer.Output nextA = layer.forward(
                    xNext.copy().setRequireGrad(true),
                    new GatedDeltaNetLayer.State(pathA.state().convState().detach(), pathA.state().recurrentState().detach()));
            GatedDeltaNetLayer.Output nextB = layer.forward(
                    xNext, new GatedDeltaNetLayer.State(ncConv, ncRec));
            assertClose(toFloatArray(nextA.output().to(Device.CPU())),
                    toFloatArray(nextB.output().to(Device.CPU())), 1e-4f, "CUDA non-contiguous state Path A vs B");
            assertClose(ncRecSnap, toFloatArray(ncRec.to(Device.CPU())), 0.0f, "CUDA non-contiguous state immutability");
        }
    }
}
