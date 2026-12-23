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

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The recurrent layers on packed sequences of unsorted lengths, with initial states and
 * gradients, against PyTorch ({@code packed} in gen_parity.py).
 *
 * @author Haifeng Li
 */
public class PackedParityTest {
    private static final ParityFixtures.Kind KIND = ParityFixtures.Kind.CONVOLUTION;
    private static ParityFixtures fixtures;

    @BeforeAll
    static void load() {
        fixtures = ParityFixtures.load("packed");
    }

    @AfterAll
    static void close() {
        fixtures.close();
    }

    private static <T extends Layer> T withWeights(T layer, String name) {
        layer.to(Device.CPU(), ScalarType.Double);
        Map<String, Tensor> state = new LinkedHashMap<>();
        String prefix = name + ".state.";
        fixtures.keys().stream().filter(k -> k.startsWith(prefix))
                .forEach(k -> state.put(k.substring(prefix.length()), fixtures.get(k)));
        layer.loadWeights(state, true);
        layer.eval();
        return layer;
    }

    private static Tensor input() {
        return fixtures.get("seq").copy().setRequireGrad(true);
    }

    private static PackedSequence pack(Tensor input) {
        return PackedSequence.packPadded(input, fixtures.get("lengths"), false, false);
    }

    private static void check(String name, Tensor input, PackedSequence output, Tensor... states) {
        fixtures.assertClose(name + ".data", output.data(), KIND);
        try (var padded = output.padPacked(false)) {
            fixtures.assertClose(name + ".padded", padded.output(), KIND);
        }
        fixtures.assertClose(name + ".hn", states[0], KIND);
        if (states.length > 1) fixtures.assertClose(name + ".cn", states[1], KIND);
        output.data().sum().add(states[0].sum()).backward();
        fixtures.assertClose(name + ".grad", input.grad().orElseThrow(), KIND);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rnnTanh", "rnnRelu"})
    void rnn(String name) {
        var layer = withWeights(new RNNLayer(3, 4, 2, name.equals("rnnRelu"), true, false, 0, true), name);
        Tensor input = input();
        var out = layer.forward(pack(input), fixtures.get("h0"));
        check(name, input, out.output(), out.hidden());
    }

    @Test
    void rnnWithoutInitialStateMatchesZeros() {
        var layer = withWeights(new RNNLayer(3, 4, 2, false, true, false, 0, true), "rnnTanh");
        var zeros = Tensor.zeros(new Tensor.Options().dtype(ScalarType.Double), 4, 3, 4);
        var expected = layer.forward(pack(input()), zeros);
        var actual = layer.forward(pack(input()), null);
        assertArrayEquals(expected.output().data().doubleArray(), actual.output().data().doubleArray(), 1E-12);
    }

    @Test
    void gru() {
        var layer = withWeights(new GRULayer(3, 4, 2, true, false, 0, true), "gru");
        Tensor input = input();
        var out = layer.forward(pack(input), fixtures.get("h0"));
        check("gru", input, out.output(), out.hidden());
    }

    @Test
    void lstm() {
        var layer = withWeights(new LSTMLayer(3, 4, 2, true, false, 0, true, 0), "lstm");
        Tensor input = input();
        var out = layer.forward(pack(input), fixtures.get("h0"), fixtures.get("c0"));
        check("lstm", input, out.output(), out.hidden(), out.cell());
    }
}
