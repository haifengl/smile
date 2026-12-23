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
package smile.deep;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Every loss, with its options, against PyTorch.
 *
 * @author Haifeng Li
 */
public class LossParityTest {
    private static Map<String, Function<Map<String, Tensor>, Tensor>> cases(Device device) {
        Map<String, Function<Map<String, Tensor>, Tensor>> cases = new LinkedHashMap<>();
        for (Reduction r : Reduction.values()) {
            String s = "." + r.name().toLowerCase();
            cases.put("crossEntropy" + s, t -> Loss.crossEntropy(Loss.CrossEntropyOptions.defaults()
                    .withWeight(t.get("cw")).withLabelSmoothing(0.1).withReduction(r)).apply(t.get("x"), t.get("cls")));
            cases.put("crossEntropy.soft" + s, t -> {
                Tensor soft = t.get("q").div(t.get("q").sum(1, true));
                return Loss.crossEntropy(Loss.CrossEntropyOptions.defaults().withWeight(t.get("cw"))
                        .withReduction(r)).apply(t.get("x"), soft);
            });
            cases.put("nll" + s, t -> Loss.nll(Loss.NllOptions.defaults().withWeight(t.get("cw")).withReduction(r))
                    .apply(t.get("logp"), t.get("cls")));
            cases.put("bceWithLogits" + s, t -> Loss.bceWithLogits(Loss.BceWithLogitsOptions.defaults()
                    .withWeight(t.get("w")).withPosWeight(t.get("cw")).withReduction(r)).apply(t.get("x"), t.get("q")));
            cases.put("bce" + s, t -> Loss.bce(t.get("w"), r).apply(t.get("q"), positive(t)));
            cases.put("multiMargin" + s, t -> Loss.multiMargin(2, 0.5, t.get("cw"), r).apply(t.get("x"), t.get("lab")));
            cases.put("ctc" + s, t -> Loss.ctc(0, r, false)
                    .apply(t.get("time"), t.get("targets"), t.get("ilen"), t.get("tlen")));
            cases.put("ctc.zeroInfinity" + s, t -> Loss.ctc(0, r, true)
                    .apply(t.get("time"), t.get("targets"), t.get("short"), t.get("tlen")));
        }
        cases.put("crossEntropy.ignore", t -> Loss.crossEntropy(Loss.CrossEntropyOptions.defaults()
                .withIgnoreIndex(3)).apply(t.get("x"), t.get("lab")));
        cases.put("default.l1", t -> Loss.l1().apply(t.get("x"), t.get("y")));
        cases.put("default.mse", t -> Loss.mse().apply(t.get("x"), t.get("y")));
        cases.put("default.nll", t -> Loss.nll().apply(t.get("logp"), t.get("lab")));
        cases.put("default.crossEntropy", t -> Loss.crossEntropy().apply(t.get("x"), t.get("lab")));
        cases.put("default.hingeEmbedding", t -> Loss.hingeEmbedding().apply(t.get("x"), t.get("sign")));
        cases.put("default.bce", t -> Loss.bce().apply(t.get("q"), positive(t)));
        cases.put("default.bceWithLogits", t -> Loss.bceWithLogits().apply(t.get("x"), t.get("q")));
        cases.put("default.smoothL1", t -> Loss.smoothL1().apply(t.get("x"), t.get("y")));
        cases.put("default.huber", t -> Loss.huber(0.7).apply(t.get("x"), t.get("y")));
        cases.put("default.kl", t -> Loss.kl().apply(t.get("logp"), t.get("q")));
        cases.put("default.marginRanking", t -> Loss.marginRanking(t.get("x"), t.get("y"), t.get("sign")));
        cases.put("default.tripletMargin", t -> Loss.tripleMarginRanking(t.get("x"), t.get("y"), t.get("z")));
        cases.put("l1.sum", t -> Loss.l1(Reduction.SUM).apply(t.get("x"), t.get("y")));
        cases.put("mse.none", t -> Loss.mse(Reduction.NONE).apply(t.get("x"), t.get("y")));
        cases.put("smoothL1.beta", t -> Loss.smoothL1(0.3, Reduction.SUM).apply(t.get("x"), t.get("y")));
        cases.put("huber.none", t -> Loss.huber(0.3, Reduction.NONE).apply(t.get("x"), t.get("y")));
        cases.put("kl.logTarget", t -> Loss.kl(true, Reduction.SUM)
                .apply(t.get("logp"), t.get("y").softmax(1).log()));
        cases.put("hingeEmbedding.margin", t -> Loss.hingeEmbedding(2.0, Reduction.SUM).apply(t.get("x"), t.get("sign")));
        cases.put("poissonNll", t -> Loss.poissonNll(true, true, Reduction.SUM).apply(t.get("x"), t.get("q")));
        cases.put("softMargin", t -> Loss.softMargin(Reduction.SUM).apply(t.get("x"), t.get("sign")));
        cases.put("multiLabelSoftMargin", t -> Loss.multiLabelSoftMargin(Reduction.MEAN)
                .apply(t.get("x"), positive(t)));
        cases.put("gaussianNll", t -> Loss.gaussianNll(Reduction.MEAN).apply(t.get("x"), t.get("y"), t.get("q")));
        cases.put("cosineEmbedding", t -> Loss.cosineEmbedding(0.2, Reduction.MEAN)
                .apply(t.get("x"), t.get("y"), t.get("sign").take(Tensor.of(new long[] {0, 4, 8, 12, 16, 20}, 6)
                        .to(device))));
        cases.put("marginRanking", t -> Loss.marginRanking(0.5, Reduction.SUM)
                .apply(t.get("x"), t.get("y"), t.get("sign")));
        cases.put("tripletMargin", t -> Loss.tripletMargin(2.0, 1.0, Reduction.SUM)
                .apply(t.get("x"), t.get("y"), t.get("z")));
        return cases;
    }

    private static Tensor positive(Map<String, Tensor> t) {
        return t.get("y").gt(0.0).to(smile.deep.tensor.ScalarType.Double);
    }

    private static void verify(Device device) {
        try (var fixtures = ParityFixtures.load("losses")) {
            Map<String, Tensor> inputs = new LinkedHashMap<>();
            for (String key : fixtures.keys()) {
                if (key.startsWith("in.")) inputs.put(key.substring(3), fixtures.get(key).to(device));
            }
            var cases = cases(device);
            // Every golden is checked.
            for (String key : fixtures.keys()) {
                if (!key.startsWith("in.")) assertTrue(cases.containsKey(key), "no case for " + key);
            }
            cases.forEach((name, loss) -> {
                Tensor actual = loss.apply(inputs);
                if (actual.dim() == 0) actual = actual.reshape(1);
                fixtures.assertClose(name, actual.to(Device.CPU()), ParityFixtures.Kind.REDUCTION);
            });
        }
    }

    @Test
    void lossesMatchPyTorch() {
        verify(Device.CPU());
    }

    @Test
    void lossesMatchPyTorchOnCuda() {
        assumeTrue(CUDA.isAvailable());
        verify(Device.CUDA());
    }

    @Test
    void lossesAreDifferentiableAndCheckArity() {
        Tensor x = Tensor.of(new float[] {0.5f, -0.5f}, 1, 2).setRequireGrad(true);
        Loss.crossEntropy().apply(x, Tensor.of(new long[] {0}, 1)).backward();
        assertTrue(x.grad().isPresent());
        assertThrows(IllegalArgumentException.class, () -> Loss.marginRanking(0, Reduction.MEAN).apply(x, x));
    }
}
