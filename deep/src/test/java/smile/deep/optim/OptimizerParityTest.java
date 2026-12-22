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

import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import smile.deep.CUDA;
import smile.deep.Optimizer;
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;
import static smile.torch.smile_torch_h.*;

/**
 * The Java optimizers against PyTorch goldens and against the native optimizers that they replace.
 *
 * @author Haifeng Li
 */
public class OptimizerParityTest {
    /** Keep in step with OPTIMIZERS in deep/tools/gen_parity.py. */
    private record Case(String name, Function<List<ParamGroup>, Optimizer> factory, Object... options) {
        @Override public String toString() { return name; }

        Optimizer create(List<ParamGroup> groups) {
            for (var group : groups) {
                for (int i = 0; i < options.length; i += 2) {
                    group.set((String) options[i], ((Number) options[i + 1]).doubleValue());
                }
            }
            return factory.apply(groups);
        }
    }

    static Stream<Case> cases() {
        return Stream.of(
                new Case("sgd", SGD::new, "lr", 0.05),
                new Case("sgd_momentum", SGD::new, "lr", 0.02, "momentum", 0.9, "dampening", 0.1, "weight_decay", 0.01),
                new Case("sgd_nesterov", SGD::new, "lr", 0.02, "momentum", 0.9, "nesterov", 1),
                new Case("adam", Adam::new, "lr", 0.01),
                new Case("adam_amsgrad", Adam::new, "lr", 0.01, "weight_decay", 0.05, "amsgrad", 1),
                new Case("adamw", AdamW::new, "lr", 0.01, "weight_decay", 0.1),
                new Case("adamw_amsgrad", AdamW::new, "lr", 0.01, "beta1", 0.8, "beta2", 0.9, "weight_decay", 0.1,
                        "amsgrad", 1),
                new Case("rmsprop", RMSprop::new, "lr", 0.005),
                new Case("rmsprop_centered", RMSprop::new, "lr", 0.005, "momentum", 0.9, "weight_decay", 0.01,
                        "centered", 1),
                new Case("adagrad", Adagrad::new, "lr", 0.1),
                new Case("adagrad_decay", Adagrad::new, "lr", 0.1, "lr_decay", 0.05, "weight_decay", 0.01,
                        "initial_accumulator_value", 0.1),
                new Case("adadelta", Adadelta::new),
                new Case("adadelta_decay", Adadelta::new, "lr", 0.5, "rho", 0.8, "weight_decay", 0.01),
                new Case("adamax", Adamax::new, "lr", 0.01),
                new Case("adamax_decay", Adamax::new, "lr", 0.01, "weight_decay", 0.05),
                new Case("nadam", NAdam::new, "lr", 0.01),
                new Case("nadam_decay", NAdam::new, "lr", 0.01, "weight_decay", 0.05, "momentum_decay", 0.01),
                new Case("nadam_decoupled", NAdam::new, "lr", 0.01, "weight_decay", 0.05,
                        "decoupled_weight_decay", 1),
                new Case("radam", RAdam::new, "lr", 0.01),
                new Case("radam_decay", RAdam::new, "lr", 0.01, "beta1", 0.8, "beta2", 0.9, "weight_decay", 0.05),
                new Case("radam_decoupled", RAdam::new, "lr", 0.01, "weight_decay", 0.05,
                        "decoupled_weight_decay", 1),
                new Case("lion", Lion::new, "lr", 0.01),
                new Case("lion_decay", Lion::new, "lr", 0.01, "beta1", 0.8, "beta2", 0.9, "weight_decay", 0.1));
    }

    static Stream<Case> lbfgsCases() {
        return Stream.of(
                new Case("lbfgs", LBFGS::new, "lr", 0.5, "max_iter", 4, "history_size", 3),
                new Case("lbfgs_wolfe", LBFGS::new, "lr", 10, "max_iter", 4, "history_size", 3, "strong_wolfe", 1));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("lbfgsCases")
    void testGivenPyTorchGoldenThenLbfgsMatchesAfter3Steps(Case c) {
        devices().forEach(device -> lbfgs(c, device));
    }

    private static void lbfgs(Case c, Device device) {
        try (var fixtures = ParityFixtures.load("optimizers");
             var x = fixtures.get("x").to(device); var y = fixtures.get("y").to(device);
             var w = parameter(fixtures.get("w0"), device); var b = parameter(fixtures.get("b0"), device);
             var optimizer = c.create(List.of(new ParamGroup(List.of(w, b))))) {
            for (int i = 0; i < 3; i++) {
                optimizer.step(() -> {
                    optimizer.zeroGrad(true);
                    var loss = loss(x, y, w, b);
                    loss.backward();
                    return loss;
                });
            }
            assertGolden(fixtures, c.name() + ".w", w);
            assertGolden(fixtures, c.name() + ".b", b);
        }
    }

    @Test
    void testGivenRosenbrockThenTheLineSearchMatchesPyTorch() {
        devices().forEach(OptimizerParityTest::rosenbrock);
    }

    private static void rosenbrock(Device device) {
        try (var fixtures = ParityFixtures.load("optimizers");
             var p = parameter(fixtures.get("rosenbrock0"), device);
             var optimizer = new LBFGS(List.of(new ParamGroup(List.of(p))
                     .set("max_iter", 5).set("history_size", 4).set("strong_wolfe", 1)))) {
            for (int i = 0; i < 4; i++) {
                optimizer.step(() -> {
                    optimizer.zeroGrad(true);
                    try (var scope = new AutoScope()) {
                        var u = scope.add(p.narrow(0, 0, 1));
                        var v = scope.add(p.narrow(0, 1, 1));
                        var a = scope.add(scope.add(u.neg()).add(1.0));
                        var square = scope.add(u.mul(u));
                        var d = scope.add(v.sub(square));
                        var first = scope.add(a.mul(a));
                        var second = scope.add(scope.add(d.mul(d)).mul(100.0));
                        var loss = scope.add(first.add(second)).sum();
                        loss.backward();
                        return loss;
                    }
                });
            }
            assertGolden(fixtures, "rosenbrock", p);
        }
    }

    /** Least squares, y ~ x w + b. */
    private static Tensor loss(Tensor x, Tensor y, Tensor w, Tensor b) {
        try (var xw = x.matmul(w); var p = xw.add(b); var e = p.sub(y); var s = e.mul(e)) {
            return s.mean();
        }
    }

    private static void backward(Tensor x, Tensor y, Tensor w, Tensor b) {
        try (var loss = loss(x, y, w, b)) {
            loss.backward();
        }
    }

    private static Tensor parameter(Tensor value) {
        try (var zero = value.mul(0.0f)) {
            return value.add(zero).setRequireGrad(true);
        }
    }

    /** Every case on the CPU, and on the GPU if there is one. */
    private static List<Device> devices() {
        return CUDA.isAvailable() ? List.of(Device.CPU(), Device.CUDA()) : List.of(Device.CPU());
    }

    private static Tensor parameter(Tensor value, Device device) {
        try (var placed = value.to(device)) {
            return parameter(placed);
        }
    }

    private static void assertGolden(ParityFixtures fixtures, String name, Tensor actual) {
        try (var host = actual.detach().to(Device.CPU())) {
            fixtures.assertClose(name, host, ParityFixtures.Kind.OPTIMIZER);
        }
    }

    private static void train(Function<List<ParamGroup>, Optimizer> factory, String name) {
        devices().forEach(device -> train(factory, name, device));
    }

    private static void train(Function<List<ParamGroup>, Optimizer> factory, String name, Device device) {
        try (var fixtures = ParityFixtures.load("optimizers");
             var x = fixtures.get("x").to(device); var y = fixtures.get("y").to(device);
             var w = parameter(fixtures.get("w0"), device); var b = parameter(fixtures.get("b0"), device)) {
            List<ParamGroup> groups = name.equals("adamw_groups")
                    ? List.of(new ParamGroup(List.of(w)).set("lr", 0.01).set("weight_decay", 0.2),
                              new ParamGroup(List.of(b)).set("lr", 0.002).set("weight_decay", 0))
                    : List.of(new ParamGroup(List.of(w, b)));
            try (var optimizer = factory.apply(groups)) {
                for (int i = 0; i < 100; i++) {
                    optimizer.zeroGrad(true);
                    backward(x, y, w, b);
                    optimizer.step();
                }
            }
            assertGolden(fixtures, name + ".w", w);
            assertGolden(fixtures, name + ".b", b);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void testGivenPyTorchGoldenThenParametersMatchAfter100Steps(Case c) {
        train(c::create, c.name());
    }

    @Test
    void testGivenTwoGroupsThenEachUsesItsOwnOptions() {
        train(AdamW::new, "adamw_groups");
    }

    /** Native optimizer against the Java one returned by a builder with the same options. */
    private record Pair(String name, Function<MemorySegment, MemorySegment> nativeFactory,
                        Function<Layer, Optimizer> javaFactory) {
        @Override public String toString() { return name; }
    }

    static Stream<Pair> pairs() {
        return Stream.of(
                new Pair("SGD", p -> smile_sgd_create(p, 0.01, 0.9, 0.01, 0, 1),
                        net -> Optimizer.sgd(net, 0.01).option("momentum", 0.9).weightDecay(0.01)
                                .option("nesterov", 1).build()),
                new Pair("Adam", p -> smile_adam_create(p, 0.001, 0.9, 0.999, 1E-8, 0.01, 1),
                        net -> Optimizer.adam(net, 0.001).weightDecay(0.01).option("amsgrad", 1).build()),
                new Pair("AdamW", p -> smile_adamw_create(p, 0.001, 0.9, 0.999, 1E-8, 0.01, 0),
                        net -> Optimizer.adamW(net, 0.001).build()),
                new Pair("RMSprop", p -> smile_rmsprop_create(p, 0.001, 0.99, 1E-8, 0.01, 0.9, 1),
                        net -> Optimizer.rmsprop(net, 0.001).weightDecay(0.01).option("momentum", 0.9)
                                .option("centered", 1).build()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pairs")
    @Tag("integration")
    void testGivenNativeOptimizerThenJavaStaysWithin1e6After1000Steps(Pair pair) {
        var nativeNet = new SequentialBlock(Layer.linear(4, 8), Layer.linear(8, 2));
        var javaNet = new SequentialBlock(Layer.linear(4, 8), Layer.linear(8, 2));
        javaNet.loadWeights(nativeNet.weights(), true);
        try (var x = Tensor.randn(32, 4); var y = Tensor.randn(32, 2);
             var optimizer = pair.javaFactory().apply(javaNet)) {
            MemorySegment params = smile_module_parameters(nativeNet.module());
            MemorySegment reference = pair.nativeFactory().apply(params);
            smile_tensor_vec_free(params);
            try {
                for (int i = 0; i < 1000; i++) {
                    smile_optimizer_zero_grad(reference);
                    mse(nativeNet, x, y);
                    smile_optimizer_step(reference);
                    optimizer.zeroGrad();
                    mse(javaNet, x, y);
                    optimizer.step();
                }
            } finally {
                smile_optimizer_free(reference);
            }
        }
        var expected = nativeNet.weights();
        javaNet.weights().forEach((name, t) ->
                assertArrayEquals(expected.get(name).floatArray(), t.floatArray(), 1E-6f, name));
    }

    private static void mse(SequentialBlock net, Tensor x, Tensor y) {
        try (var out = net.apply(x); var e = out.sub(y); var s = e.mul(e); var loss = s.mean()) {
            loss.backward();
        }
    }
}
