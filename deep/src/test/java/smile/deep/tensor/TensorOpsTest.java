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
package smile.deep.tensor;

import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import smile.torch.Aten;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The typed operators against PyTorch values ({@code typed_ops} in gen_parity.py)
 * and, where they are differentiable, finite differences.
 *
 * @author Haifeng Li
 */
public class TensorOpsTest {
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
        fixtures = ParityFixtures.load("typed_ops");
    }

    @AfterAll
    static void close() {
        if (fixtures != null) fixtures.close();
    }

    private static Case c(String name, boolean differentiable, Function<Tensor[], Tensor> fn, String... inputs) {
        return new Case(name, differentiable, fn, inputs);
    }

    static Stream<Case> cases() {
        return Stream.of(
            c("sqrt", true, in -> { Tensor p = in[0]; return p.sqrt(); }, "p"),
            c("log2", true, in -> { Tensor p = in[0]; return p.log2(); }, "p"),
            c("log10", true, in -> { Tensor p = in[0]; return p.log10(); }, "p"),
            c("square", true, in -> { Tensor x = in[0]; return x.square(); }, "x"),
            c("erf", true, in -> { Tensor x = in[0]; return x.erf(); }, "x"),
            c("erfc", true, in -> { Tensor x = in[0]; return x.erfc(); }, "x"),
            c("expm1", true, in -> { Tensor x = in[0]; return x.expm1(); }, "x"),
            c("sinh", true, in -> { Tensor x = in[0]; return x.sinh(); }, "x"),
            c("cosh", true, in -> { Tensor x = in[0]; return x.cosh(); }, "x"),
            c("asinh", true, in -> { Tensor x = in[0]; return x.asinh(); }, "x"),
            c("atan", true, in -> { Tensor x = in[0]; return x.atan(); }, "x"),
            c("reciprocal", true, in -> { Tensor p = in[0]; return p.reciprocal(); }, "p"),
            c("log1p", true, in -> { Tensor p = in[0]; return p.log1p(); }, "p"),
            c("acosh", true, in -> { Tensor h = in[0]; return h.acosh(); }, "h"),
            c("atanh", false, in -> { Tensor x = in[0]; return x.mul(0.5f).atanh(); }, "x"),
            c("floor", false, in -> { Tensor x = in[0]; return x.mul(3.0f).floor(); }, "x"),
            c("ceil", false, in -> { Tensor x = in[0]; return x.mul(3.0f).ceil(); }, "x"),
            c("round", false, in -> { Tensor x = in[0]; return x.mul(3.0f).round(); }, "x"),
            c("trunc", false, in -> { Tensor x = in[0]; return x.mul(3.0f).trunc(); }, "x"),
            c("sign", false, in -> { Tensor x = in[0]; return x.mul(3.0f).sign(); }, "x"),
            c("isnan", false, in -> { Tensor x = in[0]; return x.div(x.sub(x.take(Tensor.of(new long[]{0}, 1)))).isnan().to(ScalarType.Double); }, "x"),
            c("isinf", false, in -> { Tensor x = in[0]; return x.div(x.sub(x.take(Tensor.of(new long[]{0}, 1)))).isinf().to(ScalarType.Double); }, "x"),
            c("isfinite", false, in -> { Tensor x = in[0]; return x.div(x.sub(x.take(Tensor.of(new long[]{0}, 1)))).isfinite().to(ScalarType.Double); }, "x"),
            c("nanToNum", false, in -> { Tensor x = in[0]; return x.log().nanToNum(1, 2, 3); }, "x"),
            c("atan2", true, in -> { Tensor x = in[0]; Tensor p = in[1]; return x.atan2(p); }, "x", "p"),
            c("lerp", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.lerp(y, 0.25); }, "x", "y"),
            c("lerpTensor", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return x.lerp(y, p); }, "x", "y", "p"),
            c("clampMin", true, in -> { Tensor x = in[0]; return x.clampMin(0.1); }, "x"),
            c("clampMax", true, in -> { Tensor x = in[0]; return x.clampMax(0.1); }, "x"),
            c("maximum", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.maximum(y); }, "x", "y"),
            c("minimum", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.minimum(y); }, "x", "y"),
            c("fmod", false, in -> { Tensor x = in[0]; Tensor p = in[1]; return x.mul(5.0f).fmod(p); }, "x", "p"),
            c("fmodScalar", false, in -> { Tensor x = in[0]; return x.mul(5.0f).fmod(0.7); }, "x"),
            c("remainder", false, in -> { Tensor x = in[0]; Tensor p = in[1]; return x.mul(5.0f).remainder(p); }, "x", "p"),
            c("remainderScalar", false, in -> { Tensor x = in[0]; return x.mul(5.0f).remainder(0.7); }, "x"),
            c("addcmul", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return x.addcmul(y, p, 0.5); }, "x", "y", "p"),
            c("addcdiv", true, in -> { Tensor x = in[0]; Tensor y = in[1]; Tensor p = in[2]; return x.addcdiv(y, p, 0.5); }, "x", "y", "p"),
            c("std", true, in -> { Tensor x = in[0]; return x.std(); }, "x"),
            c("stdDim", true, in -> { Tensor x = in[0]; return x.std(1, true); }, "x"),
            c("var", true, in -> { Tensor x = in[0]; return x.var(); }, "x"),
            c("varDim", true, in -> { Tensor x = in[0]; return x.var(0, false); }, "x"),
            c("norm", true, in -> { Tensor x = in[0]; return x.norm(3); }, "x"),
            c("normDim", true, in -> { Tensor x = in[0]; return x.norm(2, 1, false); }, "x"),
            c("prod", true, in -> { Tensor x = in[0]; return x.prod(); }, "x"),
            c("prodDim", true, in -> { Tensor x = in[0]; return x.prod(1, false); }, "x"),
            c("logsumexp", true, in -> { Tensor x = in[0]; return x.logsumexp(1, true); }, "x"),
            c("argmin", false, in -> { Tensor x = in[0]; return x.argmin(1, false).to(ScalarType.Double); }, "x"),
            c("cumprod", true, in -> { Tensor x = in[0]; return x.cumprod(1); }, "x"),
            c("median", true, in -> { Tensor x = in[0]; return x.median(); }, "x"),
            c("medianDim", true, in -> { Tensor x = in[0]; return x.median(1, false)._1(); }, "x"),
            c("kthvalue", true, in -> { Tensor x = in[0]; return x.kthvalue(2, 1, false)._1(); }, "x"),
            c("mode", false, in -> { Tensor x = in[0]; return x.round().mode(1, false)._1(); }, "x"),
            c("bincount", false, in -> { Tensor x = in[0]; return Tensor.of(new long[]{0, 2, 2, 5}, 4).bincount(8).to(ScalarType.Double); }, "x"),
            c("bincountWeights", false, in -> { Tensor v = in[0]; return Tensor.of(new long[]{0, 2, 2, 5}, 4).bincount(v, 8); }, "v"),
            c("unique", false, in -> { Tensor x = in[0]; return x.mul(2.0f).round().unique(); }, "x"),
            c("sort", true, in -> { Tensor x = in[0]; return x.sort(1, true)._1(); }, "x"),
            c("argsort", false, in -> { Tensor x = in[0]; return x.argsort(0, false).to(ScalarType.Double); }, "x"),
            c("anyDim", false, in -> { Tensor x = in[0]; return x.gt(0.5).any(1, false).to(ScalarType.Double); }, "x"),
            c("allDim", false, in -> { Tensor x = in[0]; return x.gt(-0.5).all(0, true).to(ScalarType.Double); }, "x"),
            c("aminmax", true, in -> { Tensor x = in[0]; return Tensor.stack(0, x.aminmax()._1(), x.aminmax()._2()); }, "x"),
            c("nansum", false, in -> { Tensor x = in[0]; return x.log().nansum(); }, "x"),
            c("nanmean", false, in -> { Tensor x = in[0]; return x.log().nanmean(); }, "x"),
            c("indexSelect", true, in -> { Tensor x = in[0]; return x.indexSelect(0, Tensor.of(new long[]{2, 0, 2}, 3)); }, "x"),
            c("maskedFill", true, in -> { Tensor x = in[0]; return x.maskedFill(Tensor.of(new boolean[]{true,false,true,false,false,true,false,true,true,true,false,false}, 3, 4), 0.5); }, "x"),
            c("maskedSelect", true, in -> { Tensor x = in[0]; return x.maskedSelect(Tensor.of(new boolean[]{true,false,true,false,false,true,false,true,true,true,false,false}, 3, 4)); }, "x"),
            c("maskedScatter", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.maskedScatter(Tensor.of(new boolean[]{true,false,true,false,false,true,false,true,true,true,false,false}, 3, 4), y); }, "x", "y"),
            c("take", true, in -> { Tensor x = in[0]; return x.take(Tensor.of(new long[]{2, 0, 2}, 3)); }, "x"),
            c("repeat", true, in -> { Tensor x = in[0]; return x.repeat(2, 1, 2); }, "x"),
            c("repeatInterleave", true, in -> { Tensor x = in[0]; return x.repeatInterleave(2, 1); }, "x"),
            c("tile", true, in -> { Tensor x = in[0]; return x.tile(2, 2); }, "x"),
            c("roll", true, in -> { Tensor x = in[0]; return x.roll(1, 1); }, "x"),
            c("unfold", true, in -> { Tensor x = in[0]; return x.unfold(1, 2, 2); }, "x"),
            c("diagonal", true, in -> { Tensor x = in[0]; return x.diagonal(1, 0, 1); }, "x"),
            c("diag", true, in -> { Tensor v = in[0]; return v.diag(1); }, "v"),
            c("movedim", true, in -> { Tensor a = in[0]; return a.movedim(0, 2); }, "a"),
            c("swapaxes", true, in -> { Tensor a = in[0]; return a.swapaxes(0, 1); }, "a"),
            c("unbind", true, in -> { Tensor x = in[0]; return x.unbind(1)[2]; }, "x"),
            c("meshgrid", true, in -> { Tensor v = in[0]; Tensor t = in[1]; return Tensor.meshgrid("xy", v, t.indexSelect(1, Tensor.of(new long[]{0}, 1)).flatten())[1]; }, "v", "t"),
            c("broadcastTo", true, in -> { Tensor v = in[0]; return v.broadcastTo(3, 4); }, "v"),
            c("indexAdd", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.indexAdd(0, Tensor.of(new long[]{2, 0, 2}, 3), y); }, "x", "y"),
            c("indexCopy", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.indexCopy(0, Tensor.of(new long[]{2, 0, 1}, 3), y); }, "x", "y"),
            c("scatter", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.scatter(0, Tensor.of(new long[]{1,0,2,1,0,2,1,0}, 2, 4), y.indexSelect(0, Tensor.of(new long[]{0, 1}, 2))); }, "x", "y"),
            c("scatterValue", true, in -> { Tensor x = in[0]; return x.scatter(0, Tensor.of(new long[]{1,0,2,1,0,2,1,0}, 2, 4), 0.5); }, "x"),
            c("scatterAdd", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.scatterAdd(0, Tensor.of(new long[]{1,0,2,1,0,2,1,0}, 2, 4), y.indexSelect(0, Tensor.of(new long[]{0, 1}, 2))); }, "x", "y"),
            c("nonzero", false, in -> { Tensor x = in[0]; return x.gt(0).nonzero().to(ScalarType.Double); }, "x"),
            c("searchsorted", false, in -> { Tensor x = in[0]; return x.flatten().sort(0, false)._1().searchsorted(Tensor.of(new double[]{-0.5, 0, 0.5}, 3), true).to(ScalarType.Double); }, "x"),
            c("bucketize", false, in -> { Tensor x = in[0]; return x.bucketize(Tensor.of(new double[]{-0.5, 0, 0.5}, 3), false).to(ScalarType.Double); }, "x"),
            c("histc", false, in -> { Tensor x = in[0]; return x.histc(4, -1, 1); }, "x"),
            c("mm", true, in -> { Tensor x = in[0]; Tensor m = in[1]; return x.mm(m); }, "x", "m"),
            c("bmm", true, in -> { Tensor a = in[0]; Tensor b = in[1]; return a.bmm(b); }, "a", "b"),
            c("baddbmm", true, in -> { Tensor c = in[0]; Tensor a = in[1]; Tensor b = in[2]; return c.baddbmm(a, b, 0.5, 2); }, "c", "a", "b"),
            c("addmm", true, in -> { Tensor t = in[0]; Tensor x = in[1]; Tensor m = in[2]; return t.addmm(x, m, 0.5, 2); }, "t", "x", "m"),
            c("mv", true, in -> { Tensor x = in[0]; Tensor v = in[1]; return x.mv(v); }, "x", "v"),
            c("dot", true, in -> { Tensor v = in[0]; Tensor w = in[1]; return v.dot(w); }, "v", "w"),
            c("einsum", true, in -> { Tensor a = in[0]; Tensor b = in[1]; return Tensor.einsum("bij,bjk->bik", a, b); }, "a", "b"),
            c("tensordot", true, in -> { Tensor a = in[0]; Tensor b = in[1]; return a.tensordot(b, new long[]{2}, new long[]{1}); }, "a", "b"),
            c("kron", true, in -> { Tensor x = in[0]; Tensor m = in[1]; return x.kron(m); }, "x", "m"),
            c("cross", true, in -> { Tensor a = in[0]; return a.indexSelect(2, Tensor.of(new long[]{0, 1, 2}, 3)).cross(a.indexSelect(2, Tensor.of(new long[]{1, 2, 3}, 3)), 2); }, "a"),
            c("cdist", true, in -> { Tensor x = in[0]; Tensor y = in[1]; return x.cdist(y, 2); }, "x", "y"),
            c("trace", true, in -> { Tensor x = in[0]; return x.trace(); }, "x"));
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
