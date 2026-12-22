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
package smile.deep.layer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import smile.deep.Loss;
import smile.deep.Model;
import smile.deep.Optimizer;
import smile.deep.tensor.Tensor;
import smile.torch.NamedTensors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Module introspection, freezing and forward hooks (ADR-003).
 *
 * @author Haifeng Li
 */
public class ModuleIntrospectionTest {
    @BeforeAll
    static void requireNamedTensors() {
        assumeTrue(NamedTensors.available(), "no named tensors in the loaded smile_torch build");
    }

    private static List<String> describe(String kind, Map<String, Tensor> tensors) {
        List<String> lines = new ArrayList<>();
        tensors.forEach((name, t) -> {
            lines.add(kind + " " + name + " " + Arrays.toString(t.shape()));
            t.close();
        });
        return lines;
    }

    private static Map<String, float[]> values(Layer layer) {
        Map<String, float[]> values = new java.util.LinkedHashMap<>();
        layer.weights().forEach((name, t) -> {
            values.put(name, t.floatArray());
            t.close();
        });
        return values;
    }

    @Test
    void testGivenStandardLayersThenNamesAndShapesEqualPyTorch() throws IOException {
        var model = new SequentialBlock(Layer.linear(3, 4), Layer.conv2d(3, 4, 3), Layer.batchNorm2d(4),
                Layer.lstm(new LSTMLayer.Options(4, 5).numLayers(2).bidirectional(true)));
        List<String> actual = describe("parameter", model.namedParameters());
        actual.addAll(describe("buffer", model.namedBuffers()));
        try (var golden = getClass().getResourceAsStream("/parity/module_names.txt")) {
            assertNotNull(golden);
            assertEquals(new String(golden.readAllBytes(), StandardCharsets.UTF_8).lines().toList(), actual);
        }
    }

    @Test
    void testGivenNestedBlocksThenModulesAreListedAndAppliedInPyTorchOrder() {
        var linear = Layer.linear(2, 2);
        var inner = new SequentialBlock(linear);
        var outer = new SequentialBlock(inner, Layer.dropout(0.1));
        assertEquals(List.of("0", "1"), List.copyOf(outer.children().keySet()));
        assertEquals(List.of("", "0", "0.0", "1"), List.copyOf(outer.namedModules().keySet()));
        assertSame(linear, outer.namedModules().get("0.0"));

        List<Layer> visited = new ArrayList<>();
        outer.apply(visited::add);
        assertEquals(4, visited.size());
        assertSame(outer, visited.getLast());
        assertTrue(visited.indexOf(linear) < visited.indexOf(inner), "children before parents");

        assertEquals(List.of("0.0.weight", "0.0.bias"), List.copyOf(outer.namedParameters().keySet()));
        assertEquals(List.of("net.0.0.weight", "net.0.0.bias"),
                List.copyOf(outer.namedParameters("net", true).keySet()));
        assertTrue(outer.namedParameters("", false).isEmpty());
        assertEquals(6, outer.numParameters(false));
    }

    @Test
    void testGivenHooksOnNestedChildrenThenTheyFireThroughTheParents() {
        var linear = Layer.linear(2, 2);
        var outer = new SequentialBlock(new SequentialBlock(linear), new smile.deep.activation.ReLU(false));
        List<String> calls = new ArrayList<>();
        var pre = linear.registerForwardPreHook((layer, x) -> {
            calls.add("pre");
            return x.mul(0.0f);
        });
        var post = linear.registerForwardHook((layer, x, y) -> {
            calls.add("post");
            return null;
        });
        var replace = outer.registerForwardHook((layer, x, y) -> y.add(5.0f));
        Model model = new Model(outer);
        try (var x = Tensor.ones(1, 2); var out = model.forward(x); var bias = linear.namedParameters().get("bias")) {
            assertEquals(List.of("pre", "post"), calls);
            // The zeroed input leaves the bias, then ReLU, then the replaced output of the root.
            float[] b = bias.detach().floatArray();
            assertArrayEquals(new float[]{Math.max(b[0], 0) + 5, Math.max(b[1], 0) + 5}, out.floatArray(), 1E-6f);
        }
        calls.clear();
        pre.close();
        pre.close();
        post.close();
        replace.close();
        try (var x = Tensor.ones(1, 2); var out = outer.apply(x); var plain = outer.forward(x)) {
            assertArrayEquals(plain.floatArray(), out.floatArray());
        }
        assertTrue(calls.isEmpty());
    }

    @Test
    void testGivenCompositeLayerThenHooksFireOnItsChildren() {
        var attention = Layer.multiheadAttention(4, 2);
        List<String> fired = new ArrayList<>();
        attention.children().forEach((name, child) -> child.registerForwardHook((layer, x, y) -> {
            fired.add(name);
            return null;
        }));
        try (var x = Tensor.ones(1, 3, 4); var out = attention.forward(x)) {
            assertEquals(List.of("q_proj", "k_proj", "v_proj", "out_proj"), fired);
        }
    }

    @Test
    void testGivenFrozenPrefixThenTrainingLeavesItUnchanged() {
        var net = new SequentialBlock(Layer.linear(2, 2), Layer.linear(2, 1));
        assertThrows(IllegalArgumentException.class, () -> net.freeze("2"));
        assertThrows(IllegalArgumentException.class, () -> net.freeze("0.wei"));
        net.freeze("0");
        assertEquals(3, net.numParameters(true));
        var optimizer = Optimizer.SGD(new Model(net), 0.1);
        // weights() returns views of the live tensors, so copy the values out.
        var before = values(net);
        try (var x = Tensor.ones(4, 2); var y = Tensor.zeros(4, 1); var out = net.apply(x);
             var loss = Loss.mse().apply(out, y)) {
            loss.backward();
            optimizer.step();
        }
        var after = values(net);
        for (String name : before.keySet()) {
            boolean same = Arrays.equals(before.get(name), after.get(name));
            assertEquals(name.startsWith("0."), same, name);
        }
        net.unfreeze();
        assertEquals(9, net.numParameters(true));
    }

    @Test
    void testGivenGradientsThenZeroGradZerosOrDropsThem() {
        var net = Layer.linear(2, 1);
        try (var x = Tensor.ones(3, 2); var out = net.apply(x); var loss = out.sum()) {
            loss.backward();
        }
        var weight = net.namedParameters().get("weight");
        assertArrayEquals(new float[]{3, 3}, weight.grad().orElseThrow().floatArray());
        net.zeroGrad(false);
        assertArrayEquals(new float[]{0, 0}, weight.grad().orElseThrow().floatArray());
        net.zeroGrad(true);
        assertTrue(weight.grad().isEmpty());
    }

    @Test
    void testGivenModuleListAndDictThenChildrenAreNamedAsInPyTorch() {
        var list = new ModuleListLayer(Layer.linear(2, 2), Layer.linear(2, 3));
        assertEquals(2, list.size());
        assertEquals(List.of("0.weight", "0.bias", "1.weight", "1.bias"),
                List.copyOf(list.namedParameters().keySet()));
        var dict = new ModuleDictLayer().put("head", Layer.linear(2, 2)).put("tail", list);
        assertEquals(List.of("head", "tail"), List.copyOf(dict.names()));
        assertEquals(List.of("", "head", "tail", "tail.0", "tail.1"), List.copyOf(dict.namedModules().keySet()));
        assertTrue(dict.namedParameters().containsKey("tail.1.bias"));
        assertThrows(IllegalArgumentException.class, () -> dict.put("head", Layer.linear(1, 1)));
        assertThrows(IllegalArgumentException.class, () -> dict.put("a.b", Layer.linear(1, 1)));
        try (var x = Tensor.ones(2)) {
            assertThrows(UnsupportedOperationException.class, () -> list.forward(x));
        }
    }
}
