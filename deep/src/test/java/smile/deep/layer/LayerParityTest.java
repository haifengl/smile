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
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import smile.deep.Functional.Interpolation;
import smile.deep.activation.*;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The layers against torch.nn modules ({@code layers} in gen_parity.py): the Java layer loads
 * the PyTorch weights and must give the same output.
 *
 * @author Haifeng Li
 */
public class LayerParityTest {
    private static ParityFixtures fixtures;

    private record Case(String name, Supplier<Layer> layer, BiFunction<Layer, Tensor[], Tensor> run) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static Case c(String name, Supplier<Layer> layer) {
        return new Case(name, layer, (l, in) -> l.apply(in[0]));
    }

    @BeforeAll
    static void load() {
        fixtures = ParityFixtures.load("layers");
    }

    @AfterAll
    static void close() {
        fixtures.close();
    }

    static Stream<Case> cases() {
        long[] pad = {1, 2, 0, 1};
        long[] two = {2, 2}, one = {1, 1}, zero = {0, 0};
        return Stream.of(
                c("maxPool1d", () -> new MaxPool1dLayer(2)),
                c("maxPool3d", () -> new MaxPool3dLayer(2, 2, 1)),
                c("avgPool1d", () -> new AvgPool1dLayer(3, 2, 1)),
                c("avgPool3d", () -> new AvgPool3dLayer(2)),
                c("adaptiveAvgPool1d", () -> new AdaptiveAvgPool1dLayer(3)),
                c("adaptiveAvgPool3d", () -> new AdaptiveAvgPool3dLayer(2, 2, 2)),
                c("adaptiveMaxPool1d", () -> new AdaptiveMaxPool1dLayer(3)),
                c("adaptiveMaxPool2d", () -> new AdaptiveMaxPool2dLayer(2, 2)),
                c("adaptiveMaxPool3d", () -> new AdaptiveMaxPool3dLayer(2, 2, 2)),
                c("zeroPad", () -> new ZeroPadLayer(pad)),
                c("constantPad", () -> new ConstantPadLayer(0.5, pad)),
                c("reflectionPad", () -> new ReflectionPadLayer(pad)),
                c("replicationPad", () -> new ReplicationPadLayer(pad)),
                c("circularPad", () -> new CircularPadLayer(pad)),
                c("upsample", () -> new UpsampleLayer(new double[] {2, 2}, Interpolation.BILINEAR, false)),
                c("pixelShuffle", () -> new PixelShuffleLayer(2)),
                c("pixelUnshuffle", () -> new PixelUnshuffleLayer(2)),
                c("unfold", () -> new UnfoldLayer(two, one, zero, two)),
                c("fold", () -> new FoldLayer(new long[] {4, 4}, two, one, zero, two)),
                c("identity", IdentityLayer::new),
                c("flatten", FlattenLayer::new),
                c("unflatten", () -> new UnflattenLayer(2, 2, 4)),
                c("localResponseNorm", () -> new LocalResponseNormLayer(2, 0.5, 0.75, 1)),
                c("conv3d", () -> new Conv3dLayer(3, 4, 3, 2, 1, 1, 1, true)),
                c("convTranspose1d", () -> new ConvTranspose1dLayer(3, 2, 3, 2, 1, 1, 1, 1, true)),
                c("convTranspose2d", () -> new ConvTranspose2dLayer(3, 2, 3, 2, 1, 1, 1, 1, true)),
                c("convTranspose3d", () -> new ConvTranspose3dLayer(3, 2, 2, 2)),
                c("batchNorm3d", () -> new BatchNorm3dLayer(3)),
                c("instanceNorm", () -> new InstanceNormLayer(3)),
                c("instanceNormAffine", () -> new InstanceNormLayer(3, 1E-5, 0.1, true, true)),
                c("prelu", () -> new PReLULayer(3, 0.25)),
                new Case("bilinear", () -> new BilinearLayer(3, 4, 2, true),
                        (l, in) -> ((BilinearLayer) l).forward(in[0], in[1])),
                new Case("cosineSimilarity", () -> new CosineSimilarityLayer(1, 1E-8),
                        (l, in) -> ((CosineSimilarityLayer) l).forward(in[0], in[1])),
                new Case("pairwiseDistance", () -> new PairwiseDistanceLayer(2, 1E-6, false),
                        (l, in) -> ((PairwiseDistanceLayer) l).forward(in[0], in[1])),
                c("embeddingBag", () -> new EmbeddingBagLayer(5, 3, "mean")),
                c("rnn", () -> new RNNLayer(3, 4)),
                c("rnnStacked", () -> new RNNLayer(3, 4, 2, true, true, true, 0, true)),
                new Case("rnnCell", () -> new RNNCellLayer(3, 4, true),
                        (l, in) -> ((RNNCellLayer) l).forward(in[0], in[1])),
                new Case("gruCell", () -> new GRUCellLayer(3, 4, true),
                        (l, in) -> ((GRUCellLayer) l).forward(in[0], in[1])),
                c("lstmCell", () -> new LSTMCellLayer(3, 4, true)),
                c("softplus", () -> new Softplus(2, 20)),
                c("softsign", Softsign::new),
                c("threshold", () -> new Threshold(0.1, -2)),
                c("celu", () -> new CELU(0.7)),
                c("selu", SELU::new),
                c("hardtanh", () -> new Hardtanh(-0.5, 0.5)),
                c("relu6", ReLU6::new),
                c("softmin", () -> new Softmin(1)),
                c("rrelu", RReLU::new));
    }

    private static Map<String, Tensor> state(String name) {
        Map<String, Tensor> state = new LinkedHashMap<>();
        String prefix = name + ".state.";
        fixtures.keys().stream().filter(k -> k.startsWith(prefix))
                .forEach(k -> state.put(k.substring(prefix.length()), fixtures.get(k)));
        return state;
    }

    private static Tensor[] inputs(String name) {
        return Stream.of(name + ".in0", name + ".in1").filter(fixtures.keys()::contains)
                .map(fixtures::get).toArray(Tensor[]::new);
    }

    @ParameterizedTest
    @MethodSource("cases")
    void matchesPyTorch(Case c, @TempDir Path dir) {
        Layer layer = c.layer().get();
        if (layer instanceof LayerBlock block) {
            block.to(Device.CPU(), ScalarType.Double);
            Map<String, Tensor> state = state(c.name());
            block.loadWeights(state, true);
            var names = new java.util.TreeSet<>(block.namedParameters().keySet());
            names.addAll(block.namedBuffers().keySet());
            assertEquals(new java.util.TreeSet<>(state.keySet()), names, "state_dict names");
        }
        layer.eval();
        assertFalse(layer.isTraining());
        Tensor out = c.run().apply(layer, inputs(c.name()));
        fixtures.assertClose(c.name() + ".out", out, ParityFixtures.Kind.CONVOLUTION);

        // Saved weights loaded into a new layer give the same output.
        if (layer instanceof LayerBlock block && !block.namedParameters().isEmpty()) {
            String path = dir.resolve(c.name() + ".safetensors").toString();
            block.save(path);
            LayerBlock copy = (LayerBlock) c.layer().get();
            copy.to(Device.CPU(), ScalarType.Double);
            copy.load(path);
            copy.eval();
            fixtures.assertClose(c.name() + ".out", c.run().apply(copy, inputs(c.name())), ParityFixtures.Kind.CONVOLUTION);
        }
    }

    @Test
    void batchNormUpdatesRunningStatisticsInTraining() {
        var layer = new BatchNorm3dLayer(3);
        layer.to(Device.CPU(), ScalarType.Double);
        layer.train();
        Tensor out = layer.forward(fixtures.get("batchNorm3dTrain.in0"));
        fixtures.assertClose("batchNorm3dTrain.out", out, ParityFixtures.Kind.CONVOLUTION);
        fixtures.assertClose("batchNorm3dTrain.mean", layer.namedBuffers().get("running_mean"),
                ParityFixtures.Kind.CONVOLUTION);
        assertEquals(1.0, layer.namedBuffers().get("num_batches_tracked").to(ScalarType.Double).doubleValue());
    }

    @Test
    void loadStateDictLoadsBuffersAndRejectsOtherShapes() {
        var layer = new BatchNorm3dLayer(3);
        layer.to(Device.CPU(), ScalarType.Double);
        layer.loadStateDict(state("batchNorm3d"), true);
        layer.eval();
        fixtures.assertClose("batchNorm3d.out", layer.forward(fixtures.get("batchNorm3d.in0")),
                ParityFixtures.Kind.CONVOLUTION);

        // A tensor that would broadcast to the target is still the wrong tensor.
        Tensor scalar = Tensor.ones(1).to(ScalarType.Double);
        assertThrows(IllegalStateException.class, () -> layer.loadStateDict(Map.of("weight", scalar), false));
    }

    @Test
    void parametersReceiveGradients() {
        for (Layer layer : List.of(new Conv3dLayer(3, 2, 3), new ConvTranspose2dLayer(3, 2, 2, 2))) {
            long[] shape = layer instanceof Conv3dLayer ? new long[] {1, 3, 4, 4, 4} : new long[] {1, 3, 4, 4};
            layer.forward(Tensor.rand(shape)).sum().backward();
            layer.parameters().forEach(p -> assertNotNull(p.grad()));
        }
    }
}
