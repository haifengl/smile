/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.audio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.Tensor;
import static org.junit.jupiter.api.Assertions.*;

public class LogMelSpectrogramTest {
    @Test
    public void testSilenceIsTheFloor() {
        try (var mel = new LogMelSpectrogram(128, Device.CPU()); Tensor features = mel.apply(new float[0], 0)) {
            assertArrayEquals(new long[] {128, LogMelSpectrogram.FRAMES}, features.shape());
            // log10(1e-10) = -10, scaled by (x + 4) / 4.
            for (float value : features.floatArray()) {
                assertEquals(-1.5f, value, 1e-6f);
            }
        }
    }

    /**
     * Compares the features with those of transformers. Needs {@code model/whisper}
     * as written by {@code deep/tools/whisper_reference.py}.
     */
    @Test
    @Tag("integration")
    public void testMatchesTransformers() throws IOException {
        Path root = Path.of("model/whisper");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("reference")), "model/whisper/reference is not found");
        List<Path> references;
        try (var files = Files.list(root.resolve("reference"))) {
            references = files.filter(f -> f.toString().endsWith(".safetensors")).sorted().toList();
        }
        assertFalse(references.isEmpty());

        Device device = Device.preferredDevice();
        try (var mel = new LogMelSpectrogram(128, device)) {
            for (Path file : references) {
                String name = file.getFileName().toString().replace(".safetensors", "");
                float[] pcm = WavAudio.read(root.resolve("audio").resolve(name + ".wav"), LogMelSpectrogram.SAMPLE_RATE);
                var tensors = SafeTensors.read(file.toString(), Device.CPU()).tensors();
                int windows = 0;
                while (tensors.containsKey("features." + windows)) {
                    float[] expected = tensors.get("features." + windows).floatArray();
                    try (Tensor features = mel.apply(pcm, windows * LogMelSpectrogram.WINDOW_SAMPLES);
                         Tensor host = features.to(Device.CPU())) {
                        float[] actual = host.floatArray();
                        assertEquals(expected.length, actual.length);
                        float worst = 0;
                        for (int i = 0; i < expected.length; i++) {
                            worst = Math.max(worst, Math.abs(expected[i] - actual[i]));
                        }
                        System.out.printf("%s window %d: max difference %.2e%n", name, windows, worst);
                        assertTrue(worst < 1e-3f, name + " window " + windows + ": " + worst);
                    }
                    windows++;
                }
                assertTrue(windows > 0, name);
                tensors.values().forEach(Tensor::close);
            }
        }
    }
}
