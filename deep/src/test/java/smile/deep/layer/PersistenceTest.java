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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.tensor.Tensor;
import smile.torch.NamedTensors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Safetensors-default persistence of layer blocks (ADR-018, unit S2).
 *
 * @author Haifeng Li
 */
public class PersistenceTest {
    private static SequentialBlock model(int hidden) {
        return new SequentialBlock(Layer.linear(4, hidden), new BatchNorm1dLayer(hidden), Layer.linear(hidden, 2));
    }

    /** Runs a few training-mode forwards so the batch-norm running statistics differ from their initial values. */
    private static void warm(SequentialBlock net) {
        net.train();
        for (int i = 0; i < 3; i++) {
            try (var x = Tensor.randn(8, 4).mul(3.0).add(1.0); var y = net.forward(x)) {
                assertNotNull(y);
            }
        }
        net.eval();
    }

    private static boolean sameWeights(SequentialBlock a, SequentialBlock b) {
        var wa = a.weights();
        var wb = b.weights();
        if (!wa.keySet().equals(wb.keySet())) return false;
        for (var k : wa.keySet()) {
            // compare in FP64: buffers such as num_batches_tracked are int64, and floatArray() aborts the JVM on a dtype mismatch
            try (var x = wa.get(k).to(smile.deep.tensor.ScalarType.Double);
                 var y = wb.get(k).to(smile.deep.tensor.ScalarType.Double)) {
                if (!java.util.Arrays.equals(x.doubleArray(), y.doubleArray())) return false;
            }
        }
        return true;
    }

    @Test
    public void testGivenModelWhenSavedAsSafetensorsThenWeightsAndBuffersRoundTrip(@TempDir Path dir) {
        assumeTrue(NamedTensors.available(), "named tensor functions are not in the loaded smile_torch build");
        var src = model(5);
        warm(src);
        var keys = src.weights().keySet();
        assertTrue(keys.contains("0.weight") && keys.contains("1.running_mean") && keys.contains("1.running_var"),
                "weights() must include parameters and buffers: " + keys);

        String path = dir.resolve("net.safetensors").toString();
        src.save(path);
        assertTrue(Files.exists(Path.of(path)));
        assertFalse(Files.exists(Path.of(path + ".tmp")), "temporary file must be renamed");

        var dst = model(5);
        assertFalse(sameWeights(src, dst), "fresh model should differ");
        dst.load(path);
        assertTrue(sameWeights(src, dst), "all parameters and buffers must round trip");
    }

    @Test
    public void testGivenMissingFileWhenLoadThenThrowsInsteadOfSilentlyIgnoring(@TempDir Path dir) {
        var net = model(5);
        assertThrows(UncheckedIOException.class, () -> net.load(dir.resolve("absent.safetensors").toString()));
        assertThrows(UncheckedIOException.class, () -> net.load(dir.resolve("absent.pt").toString()));
        assertThrows(UncheckedIOException.class, () -> net.loadLegacy(dir.resolve("absent.pt").toString()));
    }

    @Test
    public void testGivenMismatchedModelWhenStrictLoadThenErrorNamesTheProblem(@TempDir Path dir) {
        assumeTrue(NamedTensors.available(), "named tensor functions are not in the loaded smile_torch build");
        String path = dir.resolve("a.safetensors").toString();
        model(5).save(path);
        var other = model(6);   // same key names, different shapes
        var ex = assertThrows(RuntimeException.class, () -> other.load(path));
        assertTrue(ex.getMessage().contains("shape mismatch"), ex.getMessage());

        var missing = new SequentialBlock(Layer.linear(4, 5));   // keys of the checkpoint are not all present
        var ex2 = assertThrows(RuntimeException.class, () -> missing.load(path));
        assertTrue(ex2.getMessage().contains("unexpected keys"), ex2.getMessage());
    }

    @Test
    public void testGivenUnsupportedExtensionThenRejected(@TempDir Path dir) throws IOException {
        var net = model(5);
        Path f = dir.resolve("net.bin");
        Files.writeString(f, "x");
        assertThrows(IllegalArgumentException.class, () -> net.load(f.toString()));
        assertThrows(IllegalArgumentException.class, () -> net.save(f.toString()));
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testGivenLegacyPtThenStillRoundTrips(@TempDir Path dir) {
        var src = model(5);
        warm(src);
        String path = dir.resolve("net.pt").toString();
        src.save(path);
        var dst = model(5);
        dst.load(path);
        assertTrue(Files.exists(Path.of(path)));
    }
}
