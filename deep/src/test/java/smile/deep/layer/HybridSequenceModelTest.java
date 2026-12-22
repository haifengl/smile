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
import smile.deep.activation.SiLU;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests for hybrid sequence models combining
 * {@link Conv1dLayer}, {@link LayerNormLayer}, {@link GRULayer},
 * {@link LSTMLayer}, {@link MinGRULayer}, {@link GatedDeltaNetLayer},
 * {@link Mamba2Layer}, and {@link MultiheadAttentionLayer}.
 */
public class HybridSequenceModelTest {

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

    private static void assertClose(float[] expected, float[] actual, float tol, String msg) {
        assertEquals(expected.length, actual.length, msg + " (length mismatch)");
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], actual[i], tol, msg + " at index " + i);
        }
    }

    /**
     * Reusable pre-norm residual sequence block accepting any {@link Layer}
     * sequence mixer operating on {@code (N, L, D)} tensors.
     */
    private static final class HybridResidualBlock extends LayerBlock {
        private final Layer norm1;
        private final Layer mixer;
        private final Layer norm2;
        private final SequentialBlock ffn;

        HybridResidualBlock(int dim, Layer mixer) {
            super("HybridResidualBlock");
            this.norm1 = Layer.rmsNorm(dim);
            this.mixer = mixer;
            this.norm2 = Layer.rmsNorm(dim);
            this.ffn = new SequentialBlock(
                    Layer.linear(dim, dim * 2),
                    new SiLU(true),
                    Layer.linear(dim * 2, dim)
            );
            add("norm1", norm1);
            add("mixer", mixer);
            add("norm2", norm2);
            add("ffn", ffn);
        }

        @Override
        public Tensor forward(Tensor x) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor h = x.add(mixer.forward(norm1.forward(x)));
                Tensor out = h.add(ffn.forward(norm2.forward(h)));
                out.promoteToParent();
                return out;
            } finally {
                Tensor.pop();
            }
        }
    }

    /**
     * Full hybrid sequence architecture:
     * Causal Conv1d stem -> Mamba-2 block -> Gated DeltaNet block -> GQA Causal Attention block -> LayerNorm -> Linear.
     */
    private static final class HybridSequenceNet extends LayerBlock {
        private final Conv1dLayer stemConv;
        private final HybridResidualBlock mambaBlock;
        private final HybridResidualBlock deltaBlock;
        private final HybridResidualBlock attnBlock;
        private final LayerNormLayer finalNorm;
        private final LinearLayer head;

        HybridSequenceNet(int inFeatures, int dim, int outFeatures) {
            super("HybridSequenceNet");
            this.stemConv = Layer.conv1d(inFeatures, dim, 3, true);
            this.mambaBlock = new HybridResidualBlock(dim,
                    Layer.mamba2(Mamba2Layer.options(dim).stateSize(4).headDim(4).chunkSize(4)));
            this.deltaBlock = new HybridResidualBlock(dim,
                    Layer.gatedDeltaNet(GatedDeltaNetLayer.options(dim, 2, 4).chunkSize(4)));
            this.attnBlock = new HybridResidualBlock(dim,
                    Layer.multiheadAttention(MultiheadAttentionLayer.options(dim, 4)
                            .numKvHeads(2).batchFirst(true).causal(true)));
            this.finalNorm = Layer.layerNorm(dim);
            this.head = Layer.linear(dim, outFeatures);

            add("stem_conv", stemConv);
            add("mamba_block", mambaBlock);
            add("delta_block", deltaBlock);
            add("attn_block", attnBlock);
            add("final_norm", finalNorm);
            add("head", head);
        }

        @Override
        public Tensor forward(Tensor x) {
            // x: [N, L, inFeatures]
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor h = stemConv.forward(x.transpose(1, 2)).silu().transpose(1, 2);
                h = mambaBlock.forward(h);
                h = deltaBlock.forward(h);
                h = attnBlock.forward(h);
                Tensor out = head.forward(finalNorm.forward(h));
                out.promoteToParent();
                return out;
            } finally {
                Tensor.pop();
            }
        }
    }

    @Test
    public void testGivenHybridConvMambaDeltaAttnModelWhenTrainedWithAdamWAndSavedThenLossDropsAndCheckpointMatches(
            @TempDir Path tempDir) {
        try (var scope = scoped()) {
            HybridSequenceNet net = new HybridSequenceNet(6, 16, 4);
            Model model = new Model(net);
            Optimizer opt = Optimizer.adamW(model.net(), 0.02).build();
            Loss mse = Loss.mse();

            Tensor x = Tensor.randn(4, 10, 6);
            Tensor target = Tensor.randn(4, 10, 4);

            float initialLoss = Float.NaN;
            float finalLoss = Float.NaN;
            for (int step = 0; step < 50; step++) {
                opt.zeroGrad();
                try (Tensor pred = net.forward(x);
                     Tensor loss = mse.apply(pred, target)) {
                    float v = loss.floatValue();
                    assertFalse(Float.isNaN(v) || Float.isInfinite(v), "loss must be finite at step " + step);
                    if (step == 0) initialLoss = v;
                    finalLoss = v;
                    loss.backward();
                    opt.step();
                }
            }
            assertTrue(finalLoss < initialLoss * 0.5f,
                    "Hybrid model should drop loss by >= 50%: initial=" + initialLoss + ", final=" + finalLoss);

            // Archive save / load round-trip
            net.eval();
            float[] expectedOut = toFloatArray(net.forward(x));
            String ckptPath = tempDir.resolve("hybrid_seq.pt").toString();
            net.save(ckptPath);

            HybridSequenceNet restored = new HybridSequenceNet(6, 16, 4);
            restored.load(ckptPath);
            restored.eval();
            float[] restoredOut = toFloatArray(restored.forward(x));
            assertClose(expectedOut, restoredOut, 0.0f, "Hybrid archive save/load parity");
        }
    }

    @Test
    public void testGivenAllSixSequenceMixersWhenSwappedInSameResidualBlockThenAllForwardAndTrainCleanly() {
        int dim = 16;
        try (var scope = scoped()) {
            List<Layer> mixers = List.of(
                    Layer.gru(GRULayer.options(dim, dim).batchFirst(true)),
                    Layer.lstm(LSTMLayer.options(dim, dim).batchFirst(true)),
                    Layer.minGru(MinGRULayer.options(dim, dim).batchFirst(true)),
                    Layer.gatedDeltaNet(GatedDeltaNetLayer.options(dim, 2, 4).chunkSize(4)),
                    Layer.mamba2(Mamba2Layer.options(dim).stateSize(4).headDim(4).chunkSize(4)),
                    Layer.multiheadAttention(MultiheadAttentionLayer.options(dim, 4)
                            .numKvHeads(2).batchFirst(true).causal(true))
            );

            Tensor x = Tensor.randn(2, 9, dim);
            Tensor target = Tensor.randn(2, 9, dim);
            Loss mse = Loss.mse();

            for (Layer mixer : mixers) {
                HybridResidualBlock block = new HybridResidualBlock(dim, mixer);
                Model model = new Model(block);
                Optimizer opt = Optimizer.adamW(model.net(), 0.02).weightDecay(0).build();

                opt.zeroGrad();
                Tensor y = block.forward(x);
                assertArrayEquals(new long[]{2, 9, dim}, y.shape(),
                        "Uniform (N, L, D) contract for " + mixer.getClass().getSimpleName());
                Tensor loss = mse.apply(y, target);
                float v = loss.floatValue();
                assertFalse(Float.isNaN(v) || Float.isInfinite(v),
                        "Finite loss for " + mixer.getClass().getSimpleName());
                loss.backward();
                opt.step();
            }
        }
    }

    @Test
    public void testGivenEdgeMinGruForecasterWhenSavedViaSafeTensorsThenLoadStateDictMatchesBitwise(
            @TempDir Path tempDir) throws Exception {
        try (var scope = scoped()) {
            // Edge time-series forecaster stack
            Conv1dLayer conv = Layer.conv1d(4, 8, 3, true);
            MinGRULayer minGru = Layer.minGru(MinGRULayer.options(8, 12).numLayers(2).batchFirst(true));
            LayerNormLayer ln = Layer.layerNorm(12);
            LinearLayer head = Layer.linear(12, 2);

            class EdgeForecaster extends LayerBlock {
                final Conv1dLayer c;
                final MinGRULayer g;
                final LayerNormLayer n;
                final LinearLayer h;

                EdgeForecaster(Conv1dLayer c, MinGRULayer g, LayerNormLayer n, LinearLayer h) {
                    super("EdgeForecaster");
                    this.c = c;
                    this.g = g;
                    this.n = n;
                    this.h = h;
                    add("conv", c);
                    add("mingru", g);
                    add("norm", n);
                    add("head", h);
                }

                @Override
                public Tensor forward(Tensor x) {
                    AutoScope s = new AutoScope();
                    Tensor.push(s);
                    try {
                        Tensor y = c.forward(x.transpose(1, 2)).silu().transpose(1, 2);
                        y = h.forward(n.forward(g.forward(y)));
                        y.promoteToParent();
                        return y;
                    } finally {
                        Tensor.pop();
                    }
                }
            }

            EdgeForecaster src = new EdgeForecaster(conv, minGru, ln, head);
            src.eval();
            Tensor x = Tensor.randn(3, 12, 4);
            float[] expected = toFloatArray(src.forward(x));

            // Export parameters to SafeTensors and reload via loadStateDict
            Map<String, Tensor> exported = new LinkedHashMap<>();
            String[] keys = {
                    "conv.weight", "conv.bias",
                    "mingru.proj_l0.weight", "mingru.proj_l0.bias",
                    "mingru.proj_l1.weight", "mingru.proj_l1.bias",
                    "norm.weight", "norm.bias",
                    "head.weight", "head.bias"
            };
            for (String k : keys) {
                Tensor p = smile.torch.Native.moduleParameter(src.module(), k);
                assertNotNull(p, "Missing expected parameter: " + k);
                exported.put(k, p.detach().copy());
            }

            String sfPath = tempDir.resolve("edge_forecaster.safetensors").toString();
            new SafeTensors(exported, Map.of("arch", "edge-mingru-forecaster")).write(sfPath);

            EdgeForecaster dst = new EdgeForecaster(
                    Layer.conv1d(4, 8, 3, true),
                    Layer.minGru(MinGRULayer.options(8, 12).numLayers(2).batchFirst(true)),
                    Layer.layerNorm(12),
                    Layer.linear(12, 2));
            SafeTensors sf = SafeTensors.read(sfPath, Device.CPU());
            dst.loadStateDict(sf.tensors(), true);
            dst.eval();

            assertClose(expected, toFloatArray(dst.forward(x)), 0.0f, "SafeTensors loadStateDict round-trip");
        }
    }

    @Test
    public void testGivenHybridNetWhenRun100TrainStepsInAutoScopeThenScopeDepthRemainsFlat() {
        int baseDepth = Tensor.scopeDepth();
        HybridSequenceNet net = new HybridSequenceNet(4, 8, 2);
        Model model = new Model(net);
        Optimizer opt = Optimizer.adamW(model.net(), 0.01).weightDecay(0).build();
        Loss mse = Loss.mse();

        for (int step = 0; step < 100; step++) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                Tensor x = Tensor.randn(2, 6, 4);
                Tensor y = Tensor.randn(2, 6, 2);
                opt.zeroGrad();
                Tensor pred = net.forward(x);
                Tensor loss = mse.apply(pred, y);
                loss.backward();
                opt.step();
            } finally {
                Tensor.pop();
            }
            assertEquals(baseDepth, Tensor.scopeDepth());
        }
    }
}
