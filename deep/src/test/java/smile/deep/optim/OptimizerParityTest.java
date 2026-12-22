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
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.Tensor;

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
                        "centered", 1));
    }

    /** Least squares, y ~ x w + b. */
    private static void backward(Tensor x, Tensor y, Tensor w, Tensor b) {
        try (var xw = x.matmul(w); var p = xw.add(b); var e = p.sub(y); var s = e.mul(e); var loss = s.mean()) {
            loss.backward();
        }
    }

    private static Tensor parameter(Tensor value) {
        try (var zero = value.mul(0.0f)) {
            return value.add(zero).setRequireGrad(true);
        }
    }

    private static void train(Function<List<ParamGroup>, Optimizer> factory, String name) {
        try (var fixtures = ParityFixtures.load("optimizers");
             var w = parameter(fixtures.get("w0")); var b = parameter(fixtures.get("b0"))) {
            List<ParamGroup> groups = name.equals("adamw_groups")
                    ? List.of(new ParamGroup(List.of(w)).set("lr", 0.01).set("weight_decay", 0.2),
                              new ParamGroup(List.of(b)).set("lr", 0.002).set("weight_decay", 0))
                    : List.of(new ParamGroup(List.of(w, b)));
            try (var optimizer = factory.apply(groups)) {
                for (int i = 0; i < 100; i++) {
                    optimizer.zeroGrad(true);
                    backward(fixtures.get("x"), fixtures.get("y"), w, b);
                    optimizer.step();
                }
            }
            fixtures.assertClose(name + ".w", w.detach(), ParityFixtures.Kind.OPTIMIZER);
            fixtures.assertClose(name + ".b", b.detach(), ParityFixtures.Kind.OPTIMIZER);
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

    /** Native optimizer against the Java one returned by the factory of the same signature. */
    private record Pair(String name, Function<MemorySegment, MemorySegment> nativeFactory,
                        Function<Model, Optimizer> javaFactory) {
        @Override public String toString() { return name; }
    }

    static Stream<Pair> pairs() {
        return Stream.of(
                new Pair("SGD", p -> smile_sgd_create(p, 0.01, 0.9, 0.01, 0, 1),
                        m -> Optimizer.SGD(m, 0.01, 0.9, 0.01, 0, true)),
                new Pair("Adam", p -> smile_adam_create(p, 0.001, 0.9, 0.999, 1E-8, 0.01, 1),
                        m -> Optimizer.Adam(m, 0.001, 0.9, 0.999, 1E-8, 0.01, true)),
                new Pair("AdamW", p -> smile_adamw_create(p, 0.001, 0.9, 0.999, 1E-8, 0.01, 0),
                        m -> Optimizer.AdamW(m, 0.001, 0.9, 0.999, 1E-8, 0.01, false)),
                new Pair("RMSprop", p -> smile_rmsprop_create(p, 0.001, 0.99, 1E-8, 0.01, 0.9, 1),
                        m -> Optimizer.RMSprop(m, 0.001, 0.99, 1E-8, 0.01, 0.9, true)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pairs")
    @Tag("integration")
    void testGivenNativeOptimizerThenJavaStaysWithin1e6After1000Steps(Pair pair) {
        var nativeNet = new SequentialBlock(Layer.linear(4, 8), Layer.linear(8, 2));
        var javaNet = new SequentialBlock(Layer.linear(4, 8), Layer.linear(8, 2));
        javaNet.loadWeights(nativeNet.weights(), true);
        try (var x = Tensor.randn(32, 4); var y = Tensor.randn(32, 2);
             var optimizer = pair.javaFactory().apply(new Model(javaNet))) {
            MemorySegment params = smile_module_parameters(nativeNet.module());
            MemorySegment reference = pair.nativeFactory().apply(params);
            smile_tensor_vec_free(params);
            try {
                for (int i = 0; i < 1000; i++) {
                    smile_optimizer_zero_grad(reference);
                    mse(nativeNet, x, y);
                    smile_optimizer_step(reference);
                    optimizer.reset();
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
