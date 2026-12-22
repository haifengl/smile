/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.torch;

import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import smile.deep.tensor.GradCheck;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Spike F1 of the deep-learning program (ADR-001): the autograd-capable dispatcher entry points {@link Aten#callGrad}
 * and {@link Aten#oneGrad} must differentiate correctly through ops that have no dedicated binding.
 *
 * @author Haifeng Li
 */
public class AtenGradTest {
    /** One gradient-check case. */
    record Case(String name, long[][] shapes, double[][] data, Function<Tensor[], Tensor> fn) {
        @Override public String toString() { return name; }
    }

    @BeforeAll
    static void requireGradDispatch() {
        assumeTrue(Aten.isAvailable() && Aten.isGradAvailable(),
                "smile_aten_call_ex is not in the loaded smile_torch build");
    }

    private static double[] rand(int n, long seed) { return GradCheck.values(n, seed, -1.0, 1.0); }
    private static double[] pos(int n, long seed) { return GradCheck.values(n, seed, 0.5, 2.0); }

    private static Case unary(String name, String op, double[] v, long... shape) {
        return new Case(name, new long[][]{shape}, new double[][]{v}, x -> Aten.oneGrad(op, x[0]));
    }

    static Stream<Case> cases() {
        // constant (non-differentiable) arguments are captured here
        Tensor index = Tensor.of(new long[]{2, 0, 1, 2}, 4);
        Tensor mask = Tensor.of(new boolean[]{true, false, false, true, false, true}, 2, 3);
        Tensor ctcTargets = Tensor.of(new long[]{1, 2, 2, 3}, 2, 2);

        double[] wsvd = rand(12, 7);
        double[] winv = rand(9, 8);
        for (int i = 0; i < 3; i++) winv[i * 4] += 3.0;   // well-conditioned

        return Stream.of(
            // elementwise
            unary("sqrt", "aten::sqrt", pos(6, 1), 2, 3),
            unary("erf", "aten::erf", rand(6, 2), 2, 3),
            unary("log1p", "aten::log1p", pos(6, 3), 2, 3),
            unary("sinh", "aten::sinh", rand(6, 4), 2, 3),
            new Case("atan2", new long[][]{{2, 3}, {2, 3}}, new double[][]{rand(6, 5), pos(6, 6)},
                    x -> Aten.oneGrad("aten::atan2", x[0], x[1])),
            // reductions and scans
            new Case("std.dim", new long[][]{{3, 4}}, new double[][]{rand(12, 9)},
                    x -> Aten.oneGrad("aten::std.dim", x[0], new long[]{1})),
            new Case("logsumexp", new long[][]{{3, 4}}, new double[][]{rand(12, 10)},
                    x -> Aten.oneGrad("aten::logsumexp", x[0], new long[]{1})),
            new Case("cumprod", new long[][]{{2, 4}}, new double[][]{pos(8, 11)},
                    x -> Aten.oneGrad("aten::cumprod", x[0], 1)),
            new Case("linalg_vector_norm", new long[][]{{3, 4}}, new double[][]{rand(12, 12)},
                    x -> Aten.oneGrad("aten::linalg_vector_norm", x[0], 2.0, new long[]{1})),
            // indexing and shape
            new Case("index_select", new long[][]{{3, 2}}, new double[][]{rand(6, 13)},
                    x -> Aten.oneGrad("aten::index_select", x[0], 0, index.to(smile.deep.tensor.ScalarType.Int64))),
            new Case("masked_fill", new long[][]{{2, 3}}, new double[][]{rand(6, 14)},
                    x -> Aten.oneGrad("aten::masked_fill.Scalar", x[0], mask, 0.5)),
            new Case("roll", new long[][]{{2, 4}}, new double[][]{rand(8, 15)},
                    x -> Aten.oneGrad("aten::roll", x[0], new long[]{1}, new long[]{1})),
            new Case("reflection_pad2d", new long[][]{{1, 1, 3, 3}}, new double[][]{rand(9, 16)},
                    x -> Aten.oneGrad("aten::reflection_pad2d", x[0], new long[]{1, 1, 1, 1})),
            // matmul family
            new Case("bmm", new long[][]{{2, 2, 3}, {2, 3, 2}}, new double[][]{rand(12, 17), rand(12, 18)},
                    x -> Aten.oneGrad("aten::bmm", x[0], x[1])),
            new Case("einsum", new long[][]{{2, 3}, {3, 4}}, new double[][]{rand(6, 19), rand(12, 20)},
                    x -> Aten.oneGrad("aten::einsum", "ij,jk->ik", new Tensor[]{x[0], x[1]})),
            // vision ops needed by YOLO
            new Case("upsample_bilinear2d", new long[][]{{1, 2, 3, 3}}, new double[][]{rand(18, 21)},
                    x -> Aten.oneGrad("aten::upsample_bilinear2d", x[0], new long[]{6, 6}, false)),
            new Case("upsample_nearest2d", new long[][]{{1, 2, 3, 3}}, new double[][]{rand(18, 22)},
                    x -> Aten.oneGrad("aten::upsample_nearest2d", x[0], new long[]{6, 6})),
            new Case("conv_transpose2d", new long[][]{{1, 2, 3, 3}, {2, 3, 2, 2}},
                    new double[][]{rand(18, 23), rand(24, 24)},
                    x -> Aten.oneGrad("aten::conv_transpose2d.input", x[0], x[1], null, new long[]{2, 2})),
            // linear algebra and FFT (complex output reduced through view_as_real)
            new Case("linalg_svdvals", new long[][]{{3, 4}}, new double[][]{wsvd},
                    x -> Aten.oneGrad("aten::linalg_svdvals", x[0])),
            new Case("linalg_inv", new long[][]{{3, 3}}, new double[][]{winv},
                    x -> Aten.oneGrad("aten::linalg_inv", x[0])),
            new Case("fft_rfft", new long[][]{{2, 8}}, new double[][]{rand(16, 25)},
                    x -> {
                        try (var spec = Aten.oneGrad("aten::fft_rfft", x[0])) {
                            return Aten.oneGrad("aten::view_as_real", spec);
                        }
                    }),
            // losses
            new Case("cross_entropy label_smoothing", new long[][]{{3, 4}}, new double[][]{rand(12, 26)},
                    x -> Aten.oneGrad("aten::cross_entropy_loss", x[0],
                            Tensor.of(new long[]{0, 3, 1}, 3), null, 1, -100L, 0.1)),
            new Case("ctc_loss", new long[][]{{6, 2, 4}}, new double[][]{rand(48, 27)},
                    x -> {
                        try (var lp = Aten.oneGrad("aten::log_softmax.int", x[0], 2)) {
                            return Aten.oneGrad("aten::ctc_loss.IntList", lp, ctcTargets,
                                    new long[]{6, 6}, new long[]{2, 2});
                        }
                    })
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void testGivenOpWhenCallGradThenGradientMatchesFiniteDifferences(Case c) {
        double worst = GradCheck.check(c.fn(), c.shapes(), c.data());
        System.out.printf("F1 %-32s worst scaled error %.3g%n", c.name(), worst);
        assertTrue(worst <= 1.0);
    }

    @Test
    void testGivenCallThenOutputDoesNotRequireGradButCallGradDoes() {
        try (var x = Tensor.ones(3).setRequireGrad(true);
             var plain = Aten.one("aten::sqrt", x);
             var graded = Aten.oneGrad("aten::sqrt", x)) {
            assertFalse(plain.getRequireGrad(), "Aten.call must stay inference-only");
            assertTrue(graded.getRequireGrad(), "Aten.callGrad must record a graph");
        }
    }

    @Test
    void testGivenNoGradGuardThenCallGradDoesNotRecord() {
        try (var x = Tensor.ones(3).setRequireGrad(true);
             var guard = Tensor.noGradGuard();
             var out = Aten.oneGrad("aten::sqrt", x)) {
            assertFalse(out.getRequireGrad());
        }
    }

    @Test
    void testGivenBackwardThroughCallGradThenGradientIsPopulated() {
        try (var x = Tensor.of(new double[]{4.0, 9.0}, 2).setRequireGrad(true);
             var y = Aten.oneGrad("aten::sqrt", x);
             var loss = y.sum()) {
            loss.backward();
            assertArrayEquals(new double[]{0.25, 1.0 / 6.0}, x.grad().orElseThrow().doubleArray(), 1E-12);
        }
    }

    @Test
    void testGivenDispatchOverheadThenCallGradIsCloseToTypedPath() {
        int warm = 20_000, n = 200_000;
        try (var a = Tensor.ones(8); var b = Tensor.ones(8)) {
            for (int i = 0; i < warm; i++) { a.add(b).close(); Aten.oneGrad("aten::add.Tensor", a, b).close(); }
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) a.add(b).close();
            long typed = System.nanoTime() - t0;
            t0 = System.nanoTime();
            for (int i = 0; i < n; i++) Aten.oneGrad("aten::add.Tensor", a, b).close();
            long boxed = System.nanoTime() - t0;
            double typedUs = typed / 1e3 / n, boxedUs = boxed / 1e3 / n;
            System.out.printf("F1 overhead: typed add %.2f us/op, Aten.oneGrad add %.2f us/op, delta %.2f us%n",
                    typedUs, boxedUs, boxedUs - typedUs);
            assertTrue(boxedUs - typedUs < 25.0, "boxed dispatch overhead is unexpectedly large");
        }
    }

    @Test
    void testGivenManyCallsThenNativeMemoryGrowthMatchesTypedPath() throws Exception {
        // RSS under ZGC also tracks uncollected Java garbage, so force a collection before each reading and compare the
        // grad dispatcher with controls (the existing typed path and the no-grad dispatcher) run through the same loop.
        int n = 300_000;
        try (var a = Tensor.ones(64); var b = Tensor.ones(64)) {
            long typed1 = growth(n, () -> a.mul(b).close());
            long noGrad = growth(n, () -> Aten.one("aten::mul.Tensor", a, b).close());
            long grad = growth(n, () -> Aten.oneGrad("aten::mul.Tensor", a, b).close());
            long typed2 = growth(n, () -> a.mul(b).close());
            System.out.printf("F1 leak check, RSS growth over %d calls: typed %d KB, Aten.one %d KB, Aten.oneGrad %d KB, typed again %d KB%n",
                    n, typed1, noGrad, grad, typed2);
            long control = Math.max(typed1, typed2);
            assertTrue(grad < control + 32 * 1024, "Aten.oneGrad grew " + grad + " KB vs typed control " + control + " KB");
        }
    }

    private static long growth(int n, Runnable op) throws Exception {
        for (int i = 0; i < 20_000; i++) op.run();
        System.gc();
        Thread.sleep(200);
        long before = rssKb();
        for (int i = 0; i < n; i++) op.run();
        System.gc();
        Thread.sleep(200);
        return rssKb() - before;
    }

    private static long rssKb() throws Exception {
        Process p = new ProcessBuilder("ps", "-o", "rss=", "-p", Long.toString(ProcessHandle.current().pid())).start();
        return Long.parseLong(new String(p.getInputStream().readAllBytes()).trim());
    }
}
