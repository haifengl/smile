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
package smile.deep.optim;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.layer.Layer;
import smile.deep.layer.ModuleListLayer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Parameter groups, factories and optimizer state.
 *
 * @author Haifeng Li
 */
public class OptimizerTest {
    private static SequentialBlock net() {
        return new SequentialBlock(Layer.linear(3, 4), Layer.batchNorm1d(4), Layer.linear(4, 1));
    }

    private static void step(SequentialBlock net, Optimizer optimizer) {
        optimizer.step(() -> {
            optimizer.zeroGrad(true);
            try (var x = Tensor.of(new float[]{1, 2, 3, -1, 0, 1, 2, -2, 0.5f, 0, 1, -1}, 4, 3);
                 var out = net.apply(x); var s = out.mul(out)) {
                var loss = s.mean();
                loss.backward();
                return loss;
            }
        });
    }

    private static float[] values(SequentialBlock net) {
        var buffer = java.nio.FloatBuffer.allocate(100);
        net.namedParameters().values().forEach(p -> {
            try (var d = p.detach()) {
                buffer.put(d.floatArray());
            }
        });
        return java.util.Arrays.copyOf(buffer.array(), buffer.position());
    }

    @Test
    void testGivenFactoriesThenTheyReturnTheJavaOptimizers() {
        var model = new Model(net());
        assertInstanceOf(SGD.class, Optimizer.SGD(model, 0.1));
        assertInstanceOf(Adam.class, Optimizer.Adam(model, 0.1));
        assertInstanceOf(AdamW.class, Optimizer.AdamW(model, 0.1));
        assertInstanceOf(RMSprop.class, Optimizer.RMSprop(model, 0.1));
        assertEquals(0.0, Optimizer.AdamW(model, 0.1).paramGroups().getFirst().get("weight_decay"));
        assertEquals(0.01, Optimizer.adamW(net(), 0.1).build().paramGroups().getFirst().get("weight_decay"));
    }

    @Test
    void testGivenFiltersThenParametersAreGroupedAndUnknownOptionsRejected() {
        var net = net();
        var optimizer = Optimizer.adamW(net, 1E-3).weightDecay(0.05)
                .group(p -> p.isBias() || p.isNorm(), g -> g.set("weight_decay", 0))
                .group(p -> p.name().startsWith("0."), g -> g.set("lr", 1E-4))
                .build();
        // groups follow the order of the filters, with the rest last
        var groups = optimizer.paramGroups();
        assertEquals(List.of(4, 1, 1), groups.stream().map(g -> g.params().size()).toList());
        assertArrayEquals(new double[]{1E-3, 1E-4, 1E-3}, optimizer.learningRates());
        assertEquals(0.0, groups.get(0).get("weight_decay"));
        assertEquals(0.05, groups.get(2).get("weight_decay"));
        optimizer.setLearningRate(0.5);
        assertArrayEquals(new double[]{0.5, 0.5, 0.5}, optimizer.learningRates());
        assertThrows(IllegalArgumentException.class, () -> optimizer.setLearningRate(0));
        assertThrows(IllegalArgumentException.class, () -> groups.get(0).set("momentum", 0.9));
        assertThrows(IllegalArgumentException.class, () -> Optimizer.sgd(net, 0.1).option("beta1", 0.9).build());

        var noDecay = Parameters.noDecay(net, 0.1);
        assertEquals(List.of(2, 4), noDecay.stream().map(g -> g.params().size()).toList());
    }

    @Test
    void testGivenTiedWeightsThenTheyAreOptimizedOnce() {
        var shared = Layer.linear(2, 2);
        var list = new ModuleListLayer(shared, shared);
        assertEquals(2, Optimizer.sgd(list, 0.1).build().paramGroups().getFirst().params().size());
        var weight = shared.namedParameters().get("weight");
        assertThrows(IllegalArgumentException.class,
                () -> new SGD(List.of(new ParamGroup(List.of(weight)), new ParamGroup(List.of(weight)))));
    }

    @Test
    void testGivenFrozenParameterThenItHasNoStateAndIsUnchanged() {
        var net = net();
        net.freeze("0");
        float[] before = net.namedParameters().get("0.weight").detach().floatArray();
        var optimizer = Optimizer.adam(net, 0.1).build();
        step(net, optimizer);
        assertArrayEquals(before, net.namedParameters().get("0.weight").detach().floatArray());
        try (var state = optimizer.state()) {
            assertFalse(state.tensors().containsKey("0.exp_avg"));
            assertTrue(state.tensors().containsKey("2.exp_avg"));
        }
    }

    private static List<BiFunction<SequentialBlock, Double, Optimizer>> factories() {
        return List.of(
                (n, lr) -> Optimizer.sgd(n, lr).option("momentum", 0.9).build(),
                (n, lr) -> Optimizer.adam(n, lr).option("amsgrad", 1).build(),
                (n, lr) -> Optimizer.adamW(n, lr).build(),
                (n, lr) -> Optimizer.rmsprop(n, lr).option("momentum", 0.5).option("centered", 1).build(),
                (n, lr) -> Optimizer.adagrad(n, lr).option("initial_accumulator_value", 0.1).build(),
                (n, lr) -> Optimizer.adadelta(n, lr).build(),
                (n, lr) -> Optimizer.adamax(n, lr).build(),
                (n, lr) -> Optimizer.nadam(n, lr).build(),
                (n, lr) -> Optimizer.radam(n, lr).build(),
                (n, lr) -> Optimizer.lion(n, lr).build(),
                // a history shorter than the run, so that the ring buffer wraps around
                (n, lr) -> Optimizer.lbfgs(n, lr).option("max_iter", 3).option("history_size", 4)
                        .option("strong_wolfe", 1).build());
    }

    @Test
    void testGivenSavedStateThenAResumedRunMatchesAnUninterruptedOne(@TempDir Path dir) throws IOException {
        for (var factory : factories()) {
            var full = net();
            var first = net();
            first.loadWeights(full.weights(), true);
            var a = factory.apply(full, 0.01);
            var b = factory.apply(first, 0.01);
            for (int i = 0; i < 5; i++) {
                step(full, a);
                step(first, b);
            }
            String path = dir.resolve("optimizer.safetensors").toString();
            try (var state = b.state()) {
                new SafeTensors(state.tensors(), state.scalars()).write(path);
            }
            var resumed = net();
            resumed.loadWeights(first.weights(), true);
            // a different learning rate, which loading the state must replace
            var c = factory.apply(resumed, 0.5);
            var file = SafeTensors.read(path, Device.CPU());
            try (var state = new OptimizerState(file.tensors(), file.metadata())) {
                c.loadState(state);
            }
            for (int i = 0; i < 5; i++) {
                step(full, a);
                step(resumed, c);
            }
            assertArrayEquals(values(full), values(resumed), 1E-6f, a.getClass().getSimpleName());
        }
    }

    @Test
    void testGivenStateOfAnotherOptimizerThenLoadingFailsAndChangesNothing() {
        var net = net();
        var adam = Optimizer.adam(net, 0.01).build();
        var sgd = Optimizer.sgd(net, 0.02).build();
        step(net, adam);
        try (var state = adam.state()) {
            assertThrows(IllegalArgumentException.class, () -> sgd.loadState(state));
            assertThrows(IllegalArgumentException.class,
                    () -> Optimizer.adam(Layer.linear(2, 2), 0.01).build().loadState(state));
        }
        assertArrayEquals(new double[]{0.02}, sgd.learningRates());
    }

    @Test
    void testGivenLbfgsThenItTakesOneGroupAndNeedsAClosure() {
        var net = net();
        var optimizer = Optimizer.lbfgs(net, 1).build();
        assertThrows(UnsupportedOperationException.class, optimizer::step);
        assertThrows(IllegalArgumentException.class,
                () -> Optimizer.lbfgs(net, 1).group(Parameters.NamedParameter::isBias, g -> {}).build());
    }

    @Test
    void testGivenACallerScopeThenLbfgsStateOutlivesIt() {
        var net = net();
        var optimizer = Optimizer.lbfgs(net, 1).option("strong_wolfe", 1).build();
        for (int i = 0; i < 3; i++) {
            var scope = new AutoScope();
            Tensor.push(scope);
            try {
                step(net, optimizer);
            } finally {
                Tensor.pop();
            }
        }
        try (var state = optimizer.state()) {
            assertTrue(state.tensors().containsKey("0.d"));
            assertTrue(state.tensors().containsKey("0.s.0"));
            state.tensors().values().forEach(t -> t.floatArray());
        }
        optimizer.close();
    }

    @Test
    void testGivenClosureThenStepReturnsTheLoss() {
        var net = Layer.linear(2, 1);
        var optimizer = Optimizer.sgd(net, 0.1).build();
        try (var x = Tensor.ones(1, 2)) {
            double loss = optimizer.step(() -> {
                optimizer.zeroGrad(true);
                try (var out = net.apply(x); var s = out.mul(out)) {
                    var mean = s.mean();
                    mean.backward();
                    return mean;
                }
            });
            assertTrue(loss >= 0);
        }
    }
}
