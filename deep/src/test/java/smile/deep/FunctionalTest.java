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

import smile.deep.Functional.Interpolation;
import smile.deep.Functional.Padding;
import smile.deep.tensor.Fft;
import smile.deep.tensor.GradCheck;
import smile.deep.tensor.Linalg;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import smile.torch.Aten;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code Functional}, {@code Linalg} and {@code Fft} against PyTorch values ({@code functional_ops} in gen_parity.py)
 * and, where they are differentiable, finite differences.
 *
 * @author Haifeng Li
 */
public class FunctionalTest {
    record Case(String name, boolean differentiable, Function<Tensor[], Tensor> fn, String[] inputs) {
        @Override
        public String toString() {
            return name;
        }
    }

    private static ParityFixtures fixtures;

    @BeforeAll
    static void load() {
        assumeTrue(Aten.isAvailable() && Aten.isGradAvailable());
        fixtures = ParityFixtures.load("functional_ops");
    }

    @AfterAll
    static void close() {
        if (fixtures != null) fixtures.close();
    }

    /** {@code u diag(s) vh}, which doesn't depend on the signs of the singular vectors. */
    private static Tensor reconstruct(Linalg.SVD svd) {
        return svd.u().mm(svd.s().diag(0)).mm(svd.vh());
    }

    private static Case c(String name, boolean differentiable, Function<Tensor[], Tensor> fn, String... inputs) {
        return new Case(name, differentiable, fn, inputs);
    }

    static Stream<Case> cases() {
        return Stream.of(
            c("interpolate_NEAREST_sig", true, in -> { Tensor sig = in[0]; return Functional.interpolate(sig, new long[]{9}, Interpolation.NEAREST, false); }, "sig"),
            c("interpolate_NEAREST_img", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{7, 9}, Interpolation.NEAREST, false); }, "img"),
            c("interpolate_NEAREST_vol", true, in -> { Tensor vol = in[0]; return Functional.interpolate(vol, new long[]{5, 6, 7}, Interpolation.NEAREST, false); }, "vol"),
            c("interpolate_NEAREST_EXACT_img", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{7, 9}, Interpolation.NEAREST_EXACT, false); }, "img"),
            c("interpolate_AREA_sig", true, in -> { Tensor sig = in[0]; return Functional.interpolate(sig, new long[]{3}, Interpolation.AREA, false); }, "sig"),
            c("interpolate_AREA_img", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{2, 3}, Interpolation.AREA, false); }, "img"),
            c("interpolate_AREA_vol", true, in -> { Tensor vol = in[0]; return Functional.interpolate(vol, new long[]{2, 2, 2}, Interpolation.AREA, false); }, "vol"),
            c("interpolate_LINEAR_False", true, in -> { Tensor sig = in[0]; return Functional.interpolate(sig, new long[]{9}, Interpolation.LINEAR, false); }, "sig"),
            c("interpolate_LINEAR_True", true, in -> { Tensor sig = in[0]; return Functional.interpolate(sig, new long[]{9}, Interpolation.LINEAR, true); }, "sig"),
            c("interpolate_BILINEAR_False", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{7, 9}, Interpolation.BILINEAR, false); }, "img"),
            c("interpolate_BILINEAR_True", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{7, 9}, Interpolation.BILINEAR, true); }, "img"),
            c("interpolate_BICUBIC_False", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{7, 9}, Interpolation.BICUBIC, false); }, "img"),
            c("interpolate_BICUBIC_True", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new long[]{7, 9}, Interpolation.BICUBIC, true); }, "img"),
            c("interpolate_TRILINEAR_False", true, in -> { Tensor vol = in[0]; return Functional.interpolate(vol, new long[]{5, 6, 7}, Interpolation.TRILINEAR, false); }, "vol"),
            c("interpolate_TRILINEAR_True", true, in -> { Tensor vol = in[0]; return Functional.interpolate(vol, new long[]{5, 6, 7}, Interpolation.TRILINEAR, true); }, "vol"),
            c("interpolate_scale_bilinear", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new double[]{1.7, 2.3}, Interpolation.BILINEAR, false); }, "img"),
            c("interpolate_scale_nearest", true, in -> { Tensor img = in[0]; return Functional.interpolate(img, new double[]{2, 2}, Interpolation.NEAREST, false); }, "img"),
            c("interpolate_scale_linear", true, in -> { Tensor sig = in[0]; return Functional.interpolate(sig, new double[]{1.5}, Interpolation.LINEAR, false); }, "sig"),
            c("pad_constant", true, in -> { Tensor img = in[0]; return Functional.pad(img, new long[]{1, 2, 1, 0}, Padding.CONSTANT, 0.5); }, "img"),
            c("pad_reflect", true, in -> { Tensor img = in[0]; return Functional.pad(img, new long[]{1, 2, 1, 0}, Padding.REFLECT, 0.5); }, "img"),
            c("pad_replicate", true, in -> { Tensor img = in[0]; return Functional.pad(img, new long[]{1, 2, 1, 0}, Padding.REPLICATE, 0.5); }, "img"),
            c("pad_circular", true, in -> { Tensor img = in[0]; return Functional.pad(img, new long[]{1, 2, 1, 0}, Padding.CIRCULAR, 0.5); }, "img"),
            c("oneHot", false, in -> { Tensor x = in[0]; return Functional.oneHot(Tensor.of(new long[]{0, 2, 1}, 3), 4).to(ScalarType.Double); }, "x"),
            c("normalize", true, in -> { Tensor x = in[0]; return Functional.normalize(x, 2, 1, 1E-12); }, "x"),
            c("cosineSimilarity", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.cosineSimilarity(x, y, 1, 1E-8); }, "x", "y"),
            c("pairwiseDistance", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.pairwiseDistance(x, y, 2, 1E-6, false); }, "x", "y"),
            c("linear", true, in -> { Tensor m = in[0]; Tensor v = in[1]; return Functional.linear(m, Tensor.of(new double[]{1, 2, 3, 0, 1, 0}, 2, 3), null); }, "m", "v"),
            c("bilinear", false, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.bilinear(x.indexSelect(1, Tensor.of(new long[]{0, 1, 2}, 3)), y.indexSelect(1, Tensor.of(new long[]{0, 1}, 2)), Tensor.arange(0, 12, 1).to(ScalarType.Double).div(10.0f).view(2, 3, 2), null); }, "x", "y"),
            c("conv1d", true, in -> { Tensor sig = in[0]; Tensor w1 = in[1]; Tensor bias = in[2]; return Functional.conv1d(sig, w1, bias, new long[]{2}, new long[]{1}, new long[]{1}, 1); }, "sig", "w1", "bias"),
            c("conv2d", true, in -> { Tensor img = in[0]; Tensor w2 = in[1]; Tensor bias = in[2]; return Functional.conv2d(img, w2, bias, new long[]{2, 2}, new long[]{1, 1}, new long[]{1, 1}, 1); }, "img", "w2", "bias"),
            c("conv3d", true, in -> { Tensor vol = in[0]; Tensor w3 = in[1]; return Functional.conv3d(vol, w3, null, new long[]{1, 1, 1}, new long[]{1, 1, 1}, new long[]{1, 1, 1}, 1); }, "vol", "w3"),
            c("convTranspose1d", true, in -> { Tensor sig = in[0]; Tensor tw1 = in[1]; return Functional.convTranspose1d(sig, tw1, null, new long[]{2}, new long[]{1}, new long[]{1}, 1, new long[]{1}); }, "sig", "tw1"),
            c("convTranspose2d", true, in -> { Tensor img = in[0]; Tensor tw2 = in[1]; return Functional.convTranspose2d(img, tw2, null, new long[]{2, 2}, new long[]{1, 1}, new long[]{1, 1}, 1, new long[]{1, 1}); }, "img", "tw2"),
            c("convTranspose3d", true, in -> { Tensor vol = in[0]; Tensor tw3 = in[1]; return Functional.convTranspose3d(vol, tw3, null, new long[]{2, 2, 2}, new long[]{1, 1, 1}, new long[]{0, 0, 0}, 1, new long[]{1, 1, 1}); }, "vol", "tw3"),
            c("maxPool1d", true, in -> { Tensor sig = in[0]; return Functional.maxPool1d(sig, new long[]{2}, new long[]{2}, new long[]{0}, new long[]{1}, false); }, "sig"),
            c("avgPool1d", true, in -> { Tensor sig = in[0]; return Functional.avgPool1d(sig, new long[]{2}, new long[]{1}, new long[]{1}, false, false); }, "sig"),
            c("adaptiveAvgPool1d", true, in -> { Tensor sig = in[0]; return Functional.adaptiveAvgPool1d(sig, 2); }, "sig"),
            c("adaptiveMaxPool1d", true, in -> { Tensor sig = in[0]; return Functional.adaptiveMaxPool1d(sig, 2); }, "sig"),
            c("maxPool2d", true, in -> { Tensor img = in[0]; return Functional.maxPool2d(img, new long[]{2, 2}, new long[]{2, 2}, new long[]{0, 0}, new long[]{1, 1}, false); }, "img"),
            c("avgPool2d", true, in -> { Tensor img = in[0]; return Functional.avgPool2d(img, new long[]{2, 2}, new long[]{1, 1}, new long[]{1, 1}, false, false); }, "img"),
            c("adaptiveAvgPool2d", true, in -> { Tensor img = in[0]; return Functional.adaptiveAvgPool2d(img, 2, 2); }, "img"),
            c("adaptiveMaxPool2d", true, in -> { Tensor img = in[0]; return Functional.adaptiveMaxPool2d(img, 2, 2); }, "img"),
            c("maxPool3d", true, in -> { Tensor vol = in[0]; return Functional.maxPool3d(vol, new long[]{2, 2, 2}, new long[]{2, 2, 2}, new long[]{0, 0, 0}, new long[]{1, 1, 1}, false); }, "vol"),
            c("avgPool3d", true, in -> { Tensor vol = in[0]; return Functional.avgPool3d(vol, new long[]{2, 2, 2}, new long[]{1, 1, 1}, new long[]{1, 1, 1}, false, false); }, "vol"),
            c("adaptiveAvgPool3d", true, in -> { Tensor vol = in[0]; return Functional.adaptiveAvgPool3d(vol, 2, 2, 2); }, "vol"),
            c("adaptiveMaxPool3d", true, in -> { Tensor vol = in[0]; return Functional.adaptiveMaxPool3d(vol, 2, 2, 2); }, "vol"),
            c("gridSample_bilinear", true, in -> { Tensor img = in[0]; Tensor grid = in[1]; return Functional.gridSample(img, grid, "bilinear", "reflection", false); }, "img", "grid"),
            c("gridSample_nearest", false, in -> { Tensor img = in[0]; Tensor grid = in[1]; return Functional.gridSample(img, grid, "nearest", "reflection", false); }, "img", "grid"),
            c("gridSample_bicubic", true, in -> { Tensor img = in[0]; Tensor grid = in[1]; return Functional.gridSample(img, grid, "bicubic", "reflection", false); }, "img", "grid"),
            c("affineGrid", true, in -> { Tensor theta = in[0]; return Functional.affineGrid(theta, new long[]{2, 3, 3, 4}, true); }, "theta"),
            c("unfold", true, in -> { Tensor img = in[0]; return Functional.unfold(img, new long[]{2, 2}, new long[]{1, 1}, new long[]{0, 0}, new long[]{2, 2}); }, "img"),
            c("fold", true, in -> { Tensor img = in[0]; return Functional.fold(Functional.unfold(img, new long[]{2, 2}, new long[]{1, 1}, new long[]{0, 0}, new long[]{1, 1}), new long[]{4, 6}, new long[]{2, 2}, new long[]{1, 1}, new long[]{0, 0}, new long[]{1, 1}); }, "img"),
            c("pixelShuffle", true, in -> { Tensor vol = in[0]; return Functional.pixelShuffle(vol.view(1, 4, 4, 8), 2); }, "vol"),
            c("pixelUnshuffle", true, in -> { Tensor img = in[0]; return Functional.pixelUnshuffle(img, 2); }, "img"),
            c("batchNorm", true, in -> { Tensor img = in[0]; Tensor c1 = in[1]; Tensor c2 = in[2]; return Functional.batchNorm(img, c1, c2, null, null, true, 0.1, 1E-5); }, "img", "c1", "c2"),
            c("batchNormEval", true, in -> { Tensor img = in[0]; Tensor c1 = in[1]; Tensor c2 = in[2]; return Functional.batchNorm(img, c1, c2, Tensor.of(new double[]{0.1, 0.2, 0.3}, 3), Tensor.of(new double[]{1, 2, 3}, 3), false, 0.1, 1E-5); }, "img", "c1", "c2"),
            c("instanceNorm", true, in -> { Tensor img = in[0]; return Functional.instanceNorm(img, null, null, null, null, true, 0.1, 1E-5); }, "img"),
            c("layerNorm", true, in -> { Tensor img = in[0]; return Functional.layerNorm(img, new long[]{4, 6}, null, null, 1E-5); }, "img"),
            c("groupNorm", true, in -> { Tensor img = in[0]; Tensor v = in[1]; Tensor c2 = in[2]; return Functional.groupNorm(img, 3, v, c2, 1E-5); }, "img", "v", "c2"),
            c("embeddingBag", true, in -> { Tensor emb = in[0]; return Functional.embeddingBag(emb, Tensor.of(new long[]{1, 2, 4, 0, 3}, 5), Tensor.of(new long[]{0, 3}, 2), "mean"); }, "emb"),
            c("crossEntropy_mean", true, in -> { Tensor x = in[0]; return Functional.crossEntropy(x, Tensor.of(new long[]{0, 2, 4, 1}, 4), null, -100, 0.1, Reduction.MEAN); }, "x"),
            c("gaussianNll_mean", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return Functional.gaussianNllLoss(x, y, p, Reduction.MEAN); }, "x", "y", "p"),
            c("multilabelSoftMargin_mean", true, in -> { Tensor x = in[0]; Tensor p = in[1]; return Functional.multilabelSoftMarginLoss(x, p, Reduction.MEAN); }, "x", "p"),
            c("crossEntropy_sum", true, in -> { Tensor x = in[0]; return Functional.crossEntropy(x, Tensor.of(new long[]{0, 2, 4, 1}, 4), null, -100, 0.1, Reduction.SUM); }, "x"),
            c("gaussianNll_sum", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return Functional.gaussianNllLoss(x, y, p, Reduction.SUM); }, "x", "y", "p"),
            c("multilabelSoftMargin_sum", true, in -> { Tensor x = in[0]; Tensor p = in[1]; return Functional.multilabelSoftMarginLoss(x, p, Reduction.SUM); }, "x", "p"),
            c("crossEntropy_none", true, in -> { Tensor x = in[0]; return Functional.crossEntropy(x, Tensor.of(new long[]{0, 2, 4, 1}, 4), null, -100, 0.1, Reduction.NONE); }, "x"),
            c("gaussianNll_none", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return Functional.gaussianNllLoss(x, y, p, Reduction.NONE); }, "x", "y", "p"),
            c("multilabelSoftMargin_none", true, in -> { Tensor x = in[0]; Tensor p = in[1]; return Functional.multilabelSoftMarginLoss(x, p, Reduction.NONE); }, "x", "p"),
            c("binaryCrossEntropy", true, in -> { Tensor p = in[0]; Tensor q = in[1]; return Functional.binaryCrossEntropy(p, q, null, Reduction.MEAN); }, "p", "q"),
            c("bceWithLogits", true, in -> { Tensor x = in[0]; Tensor q = in[1]; return Functional.binaryCrossEntropyWithLogits(x, q, null, Tensor.of(new double[]{2, 2, 2, 2, 2}, 5), Reduction.MEAN); }, "x", "q"),
            c("mseLoss", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.mseLoss(x, y, Reduction.MEAN); }, "x", "y"),
            c("l1Loss", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.l1Loss(x, y, Reduction.MEAN); }, "x", "y"),
            c("softMarginLoss", true, in -> { Tensor x = in[0]; return Functional.softMarginLoss(x.take(Tensor.of(new long[]{0, 1, 2, 3}, 4)), Tensor.of(new double[]{1, -1, 1, -1}, 4), Reduction.MEAN); }, "x"),
            c("smoothL1", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.smoothL1Loss(x, y, 0.5, Reduction.MEAN); }, "x", "y"),
            c("huber", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.huberLoss(x, y, 0.5, Reduction.MEAN); }, "x", "y"),
            c("nll", false, in -> { Tensor x = in[0]; return Functional.nllLoss(x.softmax(1).log(), Tensor.of(new long[]{0, 2, 4, 1}, 4), null, -100, Reduction.MEAN); }, "x"),
            c("klDiv", false, in -> { Tensor x = in[0]; Tensor q = in[1]; return Functional.klDiv(x.softmax(1).log(), q, false, Reduction.MEAN); }, "x", "q"),
            c("hinge", true, in -> { Tensor x = in[0]; return Functional.hingeEmbeddingLoss(x.take(Tensor.of(new long[]{0, 1, 2, 3}, 4)), Tensor.of(new double[]{1, -1, 1, -1}, 4), 1, Reduction.MEAN); }, "x"),
            c("marginRanking", true, in -> { Tensor x = in[0]; return Functional.marginRankingLoss(x.take(Tensor.of(new long[]{0, 1, 2, 3}, 4)), x.take(Tensor.of(new long[]{5, 6, 7, 8}, 4)), Tensor.of(new double[]{1, -1, 1, -1}, 4), 0.2, Reduction.MEAN); }, "x"),
            c("tripletMargin", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return Functional.tripletMarginLoss(x, y, p, 1, 2, Reduction.MEAN); }, "x", "y", "p"),
            c("cosineEmbedding", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return Functional.cosineEmbeddingLoss(x, y, Tensor.of(new double[]{1, -1, 1, -1}, 4), 0, Reduction.MEAN); }, "x", "y"),
            c("poissonNll", true, in -> { Tensor x = in[0]; Tensor q = in[1]; return Functional.poissonNllLoss(x, q, true, false, Reduction.MEAN); }, "x", "q"),
            c("svdvals", true, in -> { Tensor m = in[0]; return Linalg.svdvals(m); }, "m"),
            c("svd", true, in -> { Tensor m = in[0]; return reconstruct(Linalg.svd(m, false)); }, "m"),
            c("qr", true, in -> { Tensor m = in[0]; return Linalg.qr(m)._1().mm(Linalg.qr(m)._2()); }, "m"),
            c("cholesky", true, in -> { Tensor sq = in[0]; return Linalg.cholesky(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double))); }, "sq"),
            c("eigh", true, in -> { Tensor sq = in[0]; return Linalg.eigh(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double)))._1(); }, "sq"),
            c("eig", false, in -> { Tensor sq = in[0]; return Linalg.eig(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double)))._1().viewAsReal().indexSelect(1, Tensor.of(new long[]{0}, 1)).flatten().sort(0, false)._1(); }, "sq"),
            c("inv", true, in -> { Tensor sq = in[0]; return Linalg.inv(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double))); }, "sq"),
            c("pinv", true, in -> { Tensor m = in[0]; return Linalg.pinv(m); }, "m"),
            c("det", true, in -> { Tensor sq = in[0]; return Linalg.det(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double))); }, "sq"),
            c("slogdet", true, in -> { Tensor sq = in[0]; return Linalg.slogdet(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double)))._2(); }, "sq"),
            c("lstsq", false, in -> { Tensor m = in[0]; Tensor v = in[1]; return Linalg.lstsq(m.indexSelect(0, Tensor.of(new long[]{0, 1, 2}, 3)), v.view(3, 1)); }, "m", "v"),
            c("solve", true, in -> { Tensor sq = in[0]; Tensor v = in[1]; return Linalg.solve(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double)), v); }, "sq", "v"),
            c("matrixNorm", true, in -> { Tensor m = in[0]; return Linalg.matrixNorm(m); }, "m"),
            c("matrixNorm2", true, in -> { Tensor m = in[0]; return Linalg.matrixNorm(m, 2); }, "m"),
            c("vectorNorm", true, in -> { Tensor m = in[0]; return Linalg.vectorNorm(m, 3, 1, false); }, "m"),
            c("matrixPower", true, in -> { Tensor sq = in[0]; return Linalg.matrixPower(sq, 3); }, "sq"),
            c("matrixExp", true, in -> { Tensor sq = in[0]; return Linalg.matrixExp(sq); }, "sq"),
            c("luFactor", false, in -> { Tensor sq = in[0]; return Linalg.luFactor(sq.mm(sq.transpose(0, 1)).add(Tensor.eye(3).to(ScalarType.Double)))._1(); }, "sq"),
            c("rfft", true, in -> { Tensor x = in[0]; return Fft.rfft(x).viewAsReal(); }, "x"),
            c("rfftPadded", true, in -> { Tensor x = in[0]; return Fft.rfft(x, 8, 0).viewAsReal(); }, "x"),
            c("irfft", true, in -> { Tensor x = in[0]; return Fft.irfft(Fft.rfft(x), 5, -1); }, "x"),
            c("fft", true, in -> { Tensor x = in[0]; return Fft.fft(x).viewAsReal(); }, "x"),
            c("ifft", true, in -> { Tensor x = in[0]; return Fft.ifft(x).viewAsReal(); }, "x"),
            c("fft2", true, in -> { Tensor x = in[0]; return Fft.fft2(x).viewAsReal(); }, "x"),
            c("ifft2", true, in -> { Tensor x = in[0]; return Fft.ifft2(x).viewAsReal(); }, "x"),
            c("fftn", true, in -> { Tensor x = in[0]; return Fft.fftn(x).viewAsReal(); }, "x"),
            c("fftfreq", false, in -> { Tensor x = in[0]; return Fft.fftfreq(5, 0.5).to(ScalarType.Double); }, "x"),
            c("fftshift", true, in -> { Tensor x = in[0]; return Fft.fftshift(x); }, "x"));
    }

    @ParameterizedTest
    @MethodSource("cases")
    void matchesPyTorch(Case c) {
        Tensor[] in = Stream.of(c.inputs).map(n -> fixtures.get("in." + n)).toArray(Tensor[]::new);
        try (var guard = Tensor.noGradGuard(); Tensor out = c.fn.apply(in)) {
            fixtures.assertClose("out." + c.name, out, ParityFixtures.Kind.REDUCTION);
        }
    }

    static Stream<Case> differentiable() {
        return cases().filter(Case::differentiable);
    }

    @ParameterizedTest
    @MethodSource("differentiable")
    void gradientMatchesFiniteDifferences(Case c) {
        long[][] shapes = new long[c.inputs.length][];
        double[][] data = new double[c.inputs.length][];
        for (int i = 0; i < c.inputs.length; i++) {
            Tensor t = fixtures.get("in." + c.inputs[i]);
            shapes[i] = t.shape();
            data[i] = t.doubleArray();
        }
        GradCheck.check(c.fn, shapes, data);
    }
}
