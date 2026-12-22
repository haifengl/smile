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
package smile.deep.optim.lr;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import smile.deep.Optimizer;
import smile.deep.optim.Adam;
import smile.deep.optim.ParamGroup;
import smile.deep.optim.SGD;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Learning rate schedules against the sequences that PyTorch produces.
 *
 * @author Haifeng Li
 */
public class LRSchedulerTest {
    private static final int STEPS = 30;
    /** Keep in step with METRICS in deep/tools/gen_parity.py. */
    private static final double[] METRICS = {5.0, 4.0, 3.0, 3.0, 3.0, 3.0, 3.0, 2.9999, 2.0, 2.5, 2.5, 2.5, 2.5, 2.5,
            2.5, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 6.0, 6.0, 6.0, 7.0, 7.0, 7.0, 7.0};

    /** Keep in step with SCHEDULERS in deep/tools/gen_parity.py. */
    private record Case(String name, Function<Optimizer, LRScheduler> factory) {
        @Override public String toString() { return name; }
    }

    static Stream<Case> cases() {
        return Stream.of(
                new Case("step", o -> new StepLR(o, 4, 0.5)),
                new Case("multistep", o -> new MultiStepLR(o, 0.3, 3, 7, 20)),
                new Case("exponential", o -> new ExponentialLR(o, 0.9)),
                new Case("constant", o -> new ConstantLR(o, 0.25, 6)),
                new Case("linear", o -> new LinearLR(o, 0.1, 1.0, 8)),
                new Case("linear_down", o -> new LinearLR(o, 1.0, 0.2, 8)),
                new Case("polynomial", o -> new PolynomialLR(o, 12, 2.0)),
                new Case("lambda", o -> new LambdaLR(o, t -> 1.0 / (1 + t))),
                new Case("cosine", o -> new CosineAnnealingLR(o, 7, 1E-4)),
                new Case("cosine_restarts", o -> new CosineAnnealingWarmRestarts(o, 4, 2, 1E-4)),
                new Case("cosine_restarts_fixed", o -> new CosineAnnealingWarmRestarts(o, 5, 1, 0)),
                new Case("one_cycle", o -> OneCycleLR.builder(o, STEPS, 0.5, 0.2).build()),
                new Case("one_cycle_linear", o -> OneCycleLR.builder(o, STEPS + 1, 0.3).linear().threePhase()
                        .divFactors(10, 100).pctStart(0.25).build()),
                new Case("cyclic", o -> CyclicLR.builder(o, 0.01, 0.1).stepSize(4, 4).build()),
                new Case("cyclic2", o -> CyclicLR.builder(o, new double[]{0.01, 0.001}, new double[]{0.1, 0.05})
                        .stepSize(3, 5).mode(CyclicLR.Mode.TRIANGULAR2).build()),
                new Case("cyclic_exp", o -> CyclicLR.builder(o, 0.01, 0.1).stepSize(4, 4)
                        .mode(CyclicLR.Mode.EXP_RANGE).gamma(0.95).build()),
                new Case("sequential", o -> new SequentialLR(o, List.of(new LinearLR(o, 0.2, 1.0, 5),
                        new CosineAnnealingLR(o, 10, 1E-4), new ExponentialLR(o, 0.8)), 5, 15)),
                new Case("sequential_restarts", o -> new SequentialLR(o, List.of(new ConstantLR(o, 0.5, 3),
                        new CosineAnnealingWarmRestarts(o, 4, 1, 0), new StepLR(o, 3, 0.5)), 4, 14)),
                new Case("chained", o -> new ChainedScheduler(o, List.of(new LinearLR(o, 0.2, 1.0, 5),
                        new ExponentialLR(o, 0.9), new StepLR(o, 7, 0.5)))),
                new Case("chained_cosine", o -> new ChainedScheduler(o, List.of(new ConstantLR(o, 0.5, 6),
                        new CosineAnnealingLR(o, 7, 0)))),
                new Case("plateau", o -> ReduceLROnPlateau.builder(o).factor(0.5).patience(2).cooldown(1)
                        .minLr(0.02, 0.001).build()),
                new Case("plateau_max", o -> ReduceLROnPlateau.builder(o).maximize().factor(0.3).patience(1)
                        .threshold(0.05, true).build()));
    }

    private static Optimizer optimizer(String kind) {
        var first = new ParamGroup(List.of(Tensor.zeros(1))).set("lr", 0.1);
        var second = new ParamGroup(List.of(Tensor.zeros(1))).set("lr", 0.02);
        var groups = List.of(first, second);
        if (kind.equals("adam")) return new Adam(groups);
        first.set("momentum", 0.9);
        second.set("momentum", 0.9);
        return new SGD(groups);
    }

    private static void assertRow(double[] golden, int step, Optimizer optimizer, LRScheduler scheduler, String kind) {
        String momentum = kind.equals("sgd") ? "momentum" : "beta1";
        var groups = optimizer.paramGroups();
        for (int g = 0; g < 2; g++) {
            double lr = golden[step * 4 + g];
            assertEquals(lr, groups.get(g).get("lr"), 1E-12 + 1E-9 * lr, kind + " lr of group " + g + " at " + step);
            assertEquals(golden[step * 4 + 2 + g], groups.get(g).get(momentum), 1E-12,
                    kind + " momentum of group " + g + " at " + step);
        }
        assertArrayEquals(optimizer.learningRates(), scheduler.lastLrs());
    }

    private static void advance(LRScheduler scheduler, int step) {
        scheduler.step(METRICS[step - 1]);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void testGivenPyTorchGoldenThenRatesMatchAlsoAfterResuming(Case c) {
        for (String kind : List.of("sgd", "adam")) {
            double[] golden;
            try (var fixtures = ParityFixtures.load("schedulers");
                 var tensor = fixtures.get(c.name() + "." + kind)) {
                golden = tensor.doubleArray();
            }
            // uninterrupted, and saved and restored after each of a few steps
            for (int resume : new int[]{-1, 3, 5, 11, 15}) {
                var optimizer = optimizer(kind);
                var scheduler = c.factory().apply(optimizer);
                assertRow(golden, 0, optimizer, scheduler, kind);
                for (int step = 1; step <= STEPS; step++) {
                    advance(scheduler, step);
                    assertRow(golden, step, optimizer, scheduler, kind);
                    if (step == resume) {
                        var saved = scheduler.state();
                        try (var state = optimizer.state()) {
                            optimizer = optimizer(kind);
                            scheduler = c.factory().apply(optimizer);
                            optimizer.loadState(state);
                        }
                        scheduler.loadState(saved);
                    }
                }
            }
        }
    }

    @Test
    void testGivenScheduleThenTheRateIsTheFunctionOfTheStep() {
        var optimizer = optimizer("sgd");
        var scheduler = LRScheduler.schedule(optimizer, t -> 1.0 / t);
        assertArrayEquals(new double[]{0.1, 0.02}, optimizer.learningRates());
        scheduler.step();
        scheduler.step();
        assertArrayEquals(new double[]{0.5, 0.5}, optimizer.learningRates());
    }

    @Test
    void testGivenWarmupCosineThenEachGroupWarmsUpAndAnneals() {
        var optimizer = optimizer("sgd");
        var scheduler = LRScheduler.warmupCosine(optimizer, 4, 14, 0.1);
        assertEquals(StepUnit.BATCH, scheduler.unit());
        for (int step = 0; step <= 14; step++) {
            double factor = step < 4 ? (step + 1) / 5.0 : 0.1 + 0.9 * (1 + Math.cos(Math.PI * (step - 4) / 10)) / 2;
            assertArrayEquals(new double[]{0.1 * factor, 0.02 * factor}, optimizer.learningRates(), 1E-12, "" + step);
            scheduler.step();
        }
    }

    @Test
    void testGivenLinearOneCycleThenTheRateDoesNotTurnNegative() {
        var optimizer = optimizer("sgd");
        var scheduler = OneCycleLR.builder(optimizer, 10, 0.3).linear().build();
        for (int i = 0; i < 10; i++) scheduler.step();
        assertArrayEquals(new double[]{0, 0}, optimizer.learningRates());
        assertThrows(IllegalStateException.class, scheduler::step);
    }

    @Test
    void testGivenInvalidUseThenItIsRejected() {
        var optimizer = optimizer("sgd");
        var plateau = ReduceLROnPlateau.builder(optimizer).build();
        assertThrows(UnsupportedOperationException.class, plateau::step);
        assertThrows(IllegalArgumentException.class, () -> new ChainedScheduler(optimizer, List.of(plateau)));
        var other = new StepLR(optimizer("sgd"), 1, 0.5);
        assertThrows(IllegalArgumentException.class, () -> new ChainedScheduler(optimizer, List.of(other)));
        assertThrows(IllegalArgumentException.class, () -> new StepLR(optimizer, 1, 0.5).loadState(other.state()
                .entrySet().stream().collect(java.util.stream.Collectors.toMap(e -> e.getKey(),
                        e -> e.getKey().equals("scheduler") ? "LinearLR" : e.getValue()))));
        assertThrows(IllegalArgumentException.class, () -> OneCycleLR.builder(optimizer, 10, 1, 2, 3).build());
    }
}
