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
import smile.deep.tensor.Index;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit, 4-step chunked SSD vs sequential step parity, multi-chunk state continuity,
 * causality, numerical stability, autograd convergence, and AutoScope hygiene tests
 * for {@link Mamba2Layer}.
 */
public class Mamba2LayerTest {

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

    /** Runs Mamba-2 token-by-token via the L = 1 O(1) recurrent fast path. */
    private static Mamba2Layer.Output runTokenByToken(
            Mamba2Layer layer, Tensor x, Mamba2Layer.State initState) {
        long seqLen = x.size(1);
        Tensor[] outs = new Tensor[(int) seqLen];
        Mamba2Layer.State state = initState;
        for (int t = 0; t < seqLen; t++) {
            Tensor xt = x.narrow(1, t, 1);
            Mamba2Layer.Output step = layer.forward(xt, state);
            outs[t] = step.output();
            state = step.state();
        }
        return new Mamba2Layer.Output(Tensor.cat(1, outs), state);
    }

    // -----------------------------------------------------------------------
    // 1. 4-Step Chunked SSD vs O(1) Token-by-Token Recurrence Parity
    // -----------------------------------------------------------------------

    @Test
    public void testGivenVariousLengthsWhenChunkedSsdVsTokenStepThenOutputsAndStatesMatchExactly() {
        try (var scope = scoped()) {
            // dInner = 2 * 16 = 32, headDim = 8 -> numHeads = 4, numGroups = 2, stateSize = 8, chunkSize = 16
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(16)
                            .expand(2)
                            .headDim(8)
                            .numGroups(2)
                            .stateSize(8)
                            .convKernel(4)
                            .chunkSize(16)
                            .dtype(ScalarType.Double));
            layer.eval();

            assertEquals(16, layer.modelDim());
            assertEquals(32, layer.innerDim());
            assertEquals(4, layer.numHeads());
            assertEquals(2, layer.numGroups());
            assertEquals(8, layer.stateSize());

            int[] lengths = {1, 13, 16, 37, 64, 135};
            for (int len : lengths) {
                Tensor x = Tensor.randn(new Tensor.Options().dtype(ScalarType.Double), 2, len, 16);
                Mamba2Layer.Output parallel = layer.forwardWithState(x);
                Mamba2Layer.Output seq = runTokenByToken(layer, x, null);

                assertArrayEquals(new long[]{2, len, 16}, parallel.output().shape());
                assertClose(toDoubleArray(seq.output()), toDoubleArray(parallel.output()), 1e-10,
                        "FP64 SSD vs step output L=" + len);
                assertClose(toDoubleArray(seq.state().convState()), toDoubleArray(parallel.state().convState()), 1e-12,
                        "FP64 convState L=" + len);
                assertClose(toDoubleArray(seq.state().ssmState()), toDoubleArray(parallel.state().ssmState()), 1e-10,
                        "FP64 ssmState L=" + len);
            }
        }
    }

    @Test
    public void testGivenNoRmsNormAndBiasEnabledWhenChunkedSsdVsStepThenMatchesInFp32() {
        try (var scope = scoped()) {
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(12)
                            .expand(2)
                            .headDim(6)
                            .numGroups(1)
                            .stateSize(8)
                            .convKernel(3)
                            .chunkSize(12)
                            .bias(true)
                            .convBias(false)
                            .rmsNorm(false));
            layer.eval();
            assertFalse(layer.hasRmsNorm());
            assertTrue(layer.hasBias());
            assertFalse(layer.hasConvBias());
            assertNull(layer.parameter("norm_weight"));

            Tensor x = Tensor.randn(2, 29, 12);
            Mamba2Layer.Output parallel = layer.forwardWithState(x);
            Mamba2Layer.Output seq = runTokenByToken(layer, x, null);

            assertClose(toFloatArray(seq.output()), toFloatArray(parallel.output()), 1e-4f,
                    "FP32 no-rmsnorm SSD vs step");
            assertClose(toFloatArray(seq.state().ssmState()), toFloatArray(parallel.state().ssmState()), 1e-4f,
                    "FP32 no-rmsnorm ssmState");
        }
    }

    // -----------------------------------------------------------------------
    // 2. Nonzero Initial State Continuity, Immutability, Causality & Layouts
    // -----------------------------------------------------------------------

    @Test
    public void testGivenNonZeroInitialStateAndSplitSequenceWhenChainedThenMatchesFullPass() {
        try (var scope = scoped()) {
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(12).expand(2).headDim(6).numGroups(2)
                            .stateSize(8).convKernel(4).chunkSize(8));
            layer.eval();

            Mamba2Layer.State template = layer.initState(2);
            Mamba2Layer.State init = new Mamba2Layer.State(
                    Tensor.randn(template.convState().shape()).mul(0.2),
                    Tensor.randn(template.ssmState().shape()).mul(0.2));

            Tensor x = Tensor.randn(2, 31, 12);
            Tensor x1 = x.narrow(1, 0, 13);
            Tensor x2 = x.narrow(1, 13, 18);

            Mamba2Layer.Output full = layer.forward(x, init);
            Mamba2Layer.Output part1 = layer.forward(x1, init);

            float[] convSnap = toFloatArray(part1.state().convState());
            float[] ssmSnap = toFloatArray(part1.state().ssmState());

            Mamba2Layer.Output part2 = layer.forward(x2, part1.state());

            // Caller state1 must never be mutated
            assertArrayEquals(convSnap, toFloatArray(part1.state().convState()), "convState mutated");
            assertArrayEquals(ssmSnap, toFloatArray(part1.state().ssmState()), "ssmState mutated");

            Tensor chainedOut = Tensor.cat(1, part1.output(), part2.output());
            assertClose(toFloatArray(full.output()), toFloatArray(chainedOut), 1e-4f, "chained output");
            assertClose(toFloatArray(full.state().convState()), toFloatArray(part2.state().convState()), 1e-5f, "chained convState");
            assertClose(toFloatArray(full.state().ssmState()), toFloatArray(part2.state().ssmState()), 1e-4f, "chained ssmState");
        }
    }

    @Test
    public void testGivenFutureTokenPerturbedWhenForwardThenPastOutputsAreUnchanged() {
        try (var scope = scoped()) {
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(8).expand(2).headDim(4).stateSize(4).convKernel(4).chunkSize(4));
            layer.eval();

            Tensor x = Tensor.randn(1, 14, 8);
            Tensor perturbed = Tensor.cat(1,
                    x.narrow(1, 0, 7),
                    x.narrow(1, 7, 7).add(10.0));

            Tensor y1 = layer.forward(x);
            Tensor y2 = layer.forward(perturbed);

            assertClose(toFloatArray(y1.narrow(1, 0, 7)), toFloatArray(y2.narrow(1, 0, 7)), 1e-5f,
                    "Mamba2 strict causality");
        }
    }

    @Test
    public void testGivenSeqFirstAndUnbatched2DAndKernel1WhenForwardThenShapesAndValuesMatch() {
        try (var scope = scoped()) {
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(8).expand(2).headDim(4).stateSize(4)
                            .convKernel(1).chunkSize(4).batchFirst(false));
            layer.eval();
            assertFalse(layer.isBatchFirst());

            Tensor xSeqFirst = Tensor.randn(11, 2, 8); // [L=11, N=2, D=8]
            Tensor ySeqFirst = layer.forward(xSeqFirst);
            assertArrayEquals(new long[]{11, 2, 8}, ySeqFirst.shape());

            // Unbatched 2D [L=11, D=8] matches batch element 0
            Tensor x2d = xSeqFirst.narrow(1, 0, 1).squeeze(1);
            Mamba2Layer.Output out2d = layer.forwardWithState(x2d);
            assertArrayEquals(new long[]{11, 8}, out2d.output().shape());
            assertEquals(0, out2d.state().convState().size(2));
            assertClose(toFloatArray(ySeqFirst.narrow(1, 0, 1).squeeze(1)),
                    toFloatArray(out2d.output()), 1e-5f, "2D unbatched vs 3D slice 0");
        }
    }

    @Test
    public void testGivenShortSeqAndCarriedStateGradAndSequentialInterChunkFallbackThenExact() {
        try (var scope = scoped()) {
            // Short seqLen (L=2 < convKernel-1=3) matches token-by-token on output, convState, and ssmState
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(8).expand(2).headDim(4).stateSize(4).convKernel(4).chunkSize(4));
            layer.eval();
            Tensor xShort = Tensor.randn(1, 2, 8);
            Mamba2Layer.Output batchShort = layer.forwardWithState(xShort);
            Mamba2Layer.Output stepShort = runTokenByToken(layer, xShort, null);
            assertClose(toFloatArray(stepShort.output()), toFloatArray(batchShort.output()), 1e-5f, "L=2 output");
            assertClose(toFloatArray(stepShort.state().convState()), toFloatArray(batchShort.state().convState()), 1e-6f, "L=2 convState");
            assertClose(toFloatArray(stepShort.state().ssmState()), toFloatArray(batchShort.state().ssmState()), 1e-5f, "L=2 ssmState");

            // Autograd BPTT through L=1 step and initial ssmState
            Mamba2Layer.State init = layer.initState(1);
            Tensor s0 = init.ssmState().copy().setRequireGrad(true);
            Tensor x1 = Tensor.randn(1, 1, 8).setRequireGrad(true);
            Mamba2Layer.Output stepOut = layer.forward(x1, new Mamba2Layer.State(init.convState(), s0));
            stepOut.output().sum().add(stepOut.state().ssmState().sum()).backward();
            assertTrue(x1.grad().isPresent());
            assertTrue(s0.grad().isPresent());
            assertAllFinite(toFloatArray(s0.grad().orElseThrow()), "L=1 carried ssmState grad");

            // Exercise the Nc > 1024 O(L)-memory sequential inter-chunk fallback (chunkSize=1, L=1030)
            // and verify exact parity against chunkSize=64 (parallel inter-chunk matmul)
            Mamba2Layer seqFallback = Layer.mamba2(
                    Mamba2Layer.options(4).expand(1).headDim(4).stateSize(2).convKernel(2).chunkSize(1));
            Mamba2Layer parRef = Layer.mamba2(
                    Mamba2Layer.options(4).expand(1).headDim(4).stateSize(2).convKernel(2).chunkSize(64));
            // Copy all parameters from seqFallback into parRef
            String[] keys = {"in_proj.weight", "conv1d.weight", "conv1d.bias", "out_proj.weight",
                    "a_log", "dt_bias", "d_skip", "norm_weight"};
            java.util.Map<String, Tensor> sd = new java.util.LinkedHashMap<>();
            for (String k : keys) {
                sd.put(k, seqFallback.parameter(k));
            }
            parRef.loadStateDict(sd, true);
            seqFallback.eval();
            parRef.eval();

            Tensor xLong = Tensor.randn(1, 1030, 4);
            Mamba2Layer.Output outFallback = seqFallback.forwardWithState(xLong);
            Mamba2Layer.Output outPar = parRef.forwardWithState(xLong);
            assertClose(toFloatArray(outPar.output()), toFloatArray(outFallback.output()), 1e-4f,
                    "Nc>1024 sequential fallback vs parallel SSD output");
            assertClose(toFloatArray(outPar.state().ssmState()), toFloatArray(outFallback.state().ssmState()), 1e-4f,
                    "Nc>1024 sequential fallback vs parallel SSD ssmState");
        }
    }

    // -----------------------------------------------------------------------
    // 3. Long-Sequence Numerical Stability & Autograd Convergence
    // -----------------------------------------------------------------------

    @Test
    public void testGivenLongSequenceAndExtremeGatesWhenForwardBackwardThenFiniteOutputsAndGrads() {
        try (var scope = scoped()) {
            Mamba2Layer layer = Layer.mamba2(
                    Mamba2Layer.options(8).expand(2).headDim(4).stateSize(4).chunkSize(64));

            // Push dt_bias to extreme +/-20 to verify zero NaN/Inf in intra- & inter-chunk exp(diff)
            try (var noGrad = Tensor.noGradGuard();
                 Tensor dtBias = layer.parameter("dt_bias")) {
                dtBias.put_(Tensor.of(new float[]{-20.0f, 20.0f, -20.0f, 20.0f}, 4), Index.Colon);
            }

            Tensor x = Tensor.randn(1, 2048, 8).setRequireGrad(true);
            Tensor y = layer.forward(x);
            assertAllFinite(toFloatArray(y), "L=2048 Mamba2 extreme gate output");

            y.sum().backward();
            assertTrue(x.grad().isPresent());
            assertAllFinite(toFloatArray(x.grad().orElseThrow()), "L=2048 Mamba2 input grad");
            try (Tensor aLog = layer.parameter("a_log");
                 Tensor dtBias = layer.parameter("dt_bias");
                 Tensor dSkip = layer.parameter("d_skip");
                 Tensor normW = layer.parameter("norm_weight")) {
                assertTrue(aLog.grad().isPresent());
                assertTrue(dtBias.grad().isPresent());
                assertTrue(dSkip.grad().isPresent());
                assertTrue(normW.grad().isPresent());
                assertAllFinite(toFloatArray(aLog.grad().orElseThrow()), "a_log grad");
                assertAllFinite(toFloatArray(dtBias.grad().orElseThrow()), "dt_bias grad");
                assertAllFinite(toFloatArray(dSkip.grad().orElseThrow()), "d_skip grad");
                assertAllFinite(toFloatArray(normW.grad().orElseThrow()), "norm_weight grad");
            }
        }
    }

    @Test
    public void testGivenMamba2InSequentialBlockWhenTrainedWithAdamThenLossDropsSignificantly() {
        try (var scope = scoped()) {
            Mamba2Layer mamba = Layer.mamba2(
                    Mamba2Layer.options(12).expand(2).headDim(6).stateSize(8).chunkSize(8));
            SequentialBlock net = new SequentialBlock(
                    mamba,
                    Layer.layerNorm(12),
                    Layer.linear(12, 4)
            );
            Model model = new Model(net);
            Optimizer opt = Optimizer.adam(model.net(), 0.03).build();
            Loss mse = Loss.mse();

            float[] dSkipBefore = toFloatArray(mamba.parameter("d_skip"));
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

            float[] dSkipAfter = toFloatArray(mamba.parameter("d_skip"));
            boolean changed = false;
            for (int i = 0; i < dSkipBefore.length; i++) {
                if (Math.abs(dSkipAfter[i] - dSkipBefore[i]) > 1e-6f) {
                    changed = true;
                    break;
                }
            }
            assertTrue(changed, "d_skip parameter must update during Adam training");
        }
    }

    // -----------------------------------------------------------------------
    // 4. Default Constructor, Validation & AutoScope Hygiene
    // -----------------------------------------------------------------------

    @Test
    public void testGivenDefaultConstructorAndInvalidOptionsThenBehavesCorrectly() {
        try (var scope = scoped()) {
            // Default: modelDim=32, expand=2 -> dInner=64, headDim=64 -> numHeads=1
            Mamba2Layer def = Layer.mamba2(32);
            assertEquals(1, def.numHeads());
            Tensor y = def.forward(Tensor.randn(1, 5, 32));
            assertArrayEquals(new long[]{1, 5, 32}, y.shape());
        }

        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(0));
        // dInner = 2 * 10 = 20 not divisible by default headDim=64
        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(10));
        // numHeads = 2 not divisible by numGroups = 3
        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(
                Mamba2Layer.options(8).headDim(8).numGroups(3)));
        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(
                Mamba2Layer.options(32).stateSize(0)));
        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(
                Mamba2Layer.options(32).convKernel(0)));
        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(
                Mamba2Layer.options(32).chunkSize(0)));
        assertThrows(IllegalArgumentException.class, () -> Layer.mamba2(
                Mamba2Layer.options(32).rmsNormEps(Double.NaN)));

        try (var scope = scoped()) {
            Mamba2Layer layer = Layer.mamba2(Mamba2Layer.options(8).headDim(4).stateSize(4));
            assertThrows(IllegalArgumentException.class, () -> layer.initState(0));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(8)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(2, 4, 6)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.zeros(2, 0, 8)));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.zeros(0, 8)));
            Mamba2Layer.State badState = new Mamba2Layer.State(
                    Tensor.zeros(2, 24, 3), Tensor.zeros(2, 99, 4, 4));
            assertThrows(IllegalArgumentException.class, () -> layer.forward(Tensor.randn(2, 4, 8), badState));
            assertThrows(NullPointerException.class, () -> layer.to((Device) null));
            assertSame(layer, layer.to(Device.CPU()));
        }
    }

    @Test
    public void testGivenRepeatedForwardInAutoScopeThenScopeDepthRestoresCleanly() {
        int baseDepth = Tensor.scopeDepth();
        Mamba2Layer layer = Layer.mamba2(Mamba2Layer.options(8).headDim(4).stateSize(4).chunkSize(4));
        for (int i = 0; i < 25; i++) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor x = Tensor.randn(2, 10, 8);
                try (Mamba2Layer.Output out = layer.forwardWithState(x)) {
                    assertEquals(3, out.output().dim());
                }
            } finally {
                Tensor.pop();
            }
            assertEquals(baseDepth, Tensor.scopeDepth());
        }
    }
}
