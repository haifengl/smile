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
package smile.deep;

import java.util.Arrays;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.layer.Layer;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.torch.RngNative;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * @author Haifeng Li
 */
public class RandomTest {
    @BeforeAll
    static void requireGenerators() {
        assumeTrue(RngNative.isAvailable(), "no random generators in the loaded smile_torch build");
    }

    private static float[] floats(Supplier<Tensor> supplier) {
        try (var t = supplier.get(); var cpu = t.to(Device.CPU())) {
            return cpu.floatArray();
        }
    }

    private static float[] dropout() {
        var layer = Layer.dropout(0.5);
        layer.train();
        try (var x = Tensor.ones(256)) {
            return floats(() -> layer.forward(x));
        }
    }

    @Test
    void testGivenSameSeedThenRandAndDropoutAreIdentical() {
        Torch.manualSeed(7);
        assertEquals(7, Torch.initialSeed());
        float[] uniform = floats(() -> Tensor.rand(64));
        float[] normal = floats(() -> Tensor.randn(64));
        float[] dropped = dropout();
        Torch.manualSeed(7);
        assertArrayEquals(uniform, floats(() -> Tensor.rand(64)));
        assertArrayEquals(normal, floats(() -> Tensor.randn(64)));
        assertArrayEquals(dropped, dropout());
        Torch.manualSeed(8);
        assertFalse(Arrays.equals(uniform, floats(() -> Tensor.rand(64))));
    }

    @Test
    void testGivenSavedStateThenTheGlobalSequenceResumes() {
        Torch.manualSeed(1);
        Tensor.rand(10).close();
        byte[] state = Torch.rngState(Device.CPU());
        float[] next = floats(() -> Tensor.rand(64));
        float[] dropped = dropout();
        Torch.setRngState(Device.CPU(), state);
        assertArrayEquals(next, floats(() -> Tensor.rand(64)));
        assertArrayEquals(dropped, dropout());
        assertThrows(IllegalStateException.class, () -> Torch.setRngState(Device.CPU(), new byte[3]));
    }

    @Test
    void testGivenGeneratorThenItsStreamIsReproducibleAndIndependent() {
        checkGenerator(Device.CPU());
    }

    @Test
    @Tag("cuda")
    void testGivenCudaThenSeedStateAndGeneratorAreReproducible() {
        assumeTrue(CUDA.isAvailable(), "CUDA is not available");
        var options = new Tensor.Options().device(Device.CUDA());
        Torch.manualSeed(7);
        byte[] state = Torch.rngState(Device.CUDA());
        float[] first = floats(() -> Tensor.rand(options, 64));
        Torch.manualSeed(7);
        assertArrayEquals(first, floats(() -> Tensor.rand(options, 64)));
        Torch.setRngState(Device.CUDA(), state);
        assertArrayEquals(first, floats(() -> Tensor.rand(options, 64)));
        checkGenerator(Device.CUDA());
    }

    private static void checkGenerator(Device device) {
        try (var g = Generator.of(device, 42)) {
            assertEquals(42, g.initialSeed());
            byte[] global = Torch.rngState(device);
            float[] uniform = floats(() -> Tensor.rand(g, 4, 8));
            float[] normal = floats(() -> Tensor.randn(g, 32));
            assertArrayEquals(global, Torch.rngState(device), "a generator must not advance the global stream");

            byte[] state = g.state();
            long[] ints = longs(() -> Tensor.randint(g, -3, 3, 100));
            long[] drawn = longs(() -> multinomial(device, g));
            float[] coins = floats(() -> Tensor.zeros(new Tensor.Options().device(device), 100).bernoulli_(0.5, g));
            g.setState(state);
            assertArrayEquals(ints, longs(() -> Tensor.randint(g, -3, 3, 100)));
            assertArrayEquals(drawn, longs(() -> multinomial(device, g)));
            assertArrayEquals(coins,
                    floats(() -> Tensor.zeros(new Tensor.Options().device(device), 100).bernoulli_(0.5, g)));
            assertTrue(Arrays.stream(ints).allMatch(i -> i >= -3 && i < 3));

            g.manualSeed(42);
            assertArrayEquals(uniform, floats(() -> Tensor.rand(g, 4, 8)));
            assertArrayEquals(normal, floats(() -> Tensor.randn(g, 32)));
        }
    }

    private static Tensor multinomial(Device device, Generator g) {
        try (var weights = Tensor.ones(10); var moved = weights.to(device)) {
            return moved.multinomial(20, true, g);
        }
    }

    private static long[] longs(Supplier<Tensor> supplier) {
        try (var t = supplier.get(); var cpu = t.to(Device.CPU())) {
            return cpu.longArray();
        }
    }

    @Test
    void testGivenDeterministicFlagThenItCanBeToggled() {
        boolean before = Torch.isDeterministic();
        try {
            Torch.useDeterministicAlgorithms(true);
            assertTrue(Torch.isDeterministic());
            Torch.useDeterministicAlgorithms(false);
            assertFalse(Torch.isDeterministic());
        } finally {
            Torch.useDeterministicAlgorithms(before);
        }
    }
}
