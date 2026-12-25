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
package smile.asr.audio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import static org.junit.jupiter.api.Assertions.*;

public class WhisperEncoderTest {
    private static final WhisperEncoder.Config TINY = new WhisperEncoder.Config(4, 6, 8, 2, 16, 2);

    /** A tiny model in float32, whatever default type other tests left behind. */
    private static WhisperEncoder tiny() {
        WhisperEncoder encoder = new WhisperEncoder(TINY);
        encoder.to(Device.CPU(), ScalarType.Float);
        return encoder;
    }

    /** Small values for every weight of an encoder, by name. */
    private static Map<String, Tensor> weights(WhisperEncoder encoder) {
        Map<String, Tensor> weights = new LinkedHashMap<>();
        encoder.namedParameters().forEach((name, p) -> {
            float[] values = new float[Math.toIntExact(java.util.Arrays.stream(p.shape()).reduce(1, (a, b) -> a * b))];
            for (int i = 0; i < values.length; i++) {
                values[i] = 0.1f * (float) Math.sin(i + name.hashCode() % 100);
            }
            weights.put(name, Tensor.of(values, p.shape()));
        });
        return weights;
    }

    @Test
    public void testNamesFollowTheCheckpoint() {
        var names = new WhisperEncoder(TINY).namedParameters().keySet();
        assertTrue(names.containsAll(List.of("conv1.weight", "conv1.bias", "conv2.weight", "embed_positions.weight",
                "layers.0.self_attn.q_proj.weight", "layers.0.self_attn.k_proj.weight",
                "layers.1.self_attn.out_proj.bias", "layers.1.self_attn_layer_norm.weight",
                "layers.1.fc2.bias", "layers.1.final_layer_norm.bias", "layer_norm.weight")), names.toString());
        assertFalse(names.contains("layers.0.self_attn.k_proj.bias"));
    }

    @Test
    public void testForwardHalvesTheFramesAndKeepsBatchRowsApart() {
        WhisperEncoder encoder = tiny();
        encoder.loadWeights(weights(encoder));
        encoder.eval();

        float[] features = new float[2 * 4 * 12];
        for (int i = 0; i < features.length; i++) {
            features[i] = (float) Math.cos(i);
        }
        float[] single = java.util.Arrays.copyOfRange(features, 4 * 12, features.length);
        try (Tensor both = encoder.forward(Tensor.of(features, 2, 4, 12));
             Tensor second = encoder.forward(Tensor.of(single, 1, 4, 12))) {
            assertArrayEquals(new long[] {2, 6, 8}, both.shape());
            float[] a = both.floatArray();
            assertArrayEquals(java.util.Arrays.copyOfRange(a, 6 * 8, a.length), second.floatArray(), 1e-5f);
        }
    }

    @Test
    public void testLoadRejectsMissingUnexpectedAndMisshapenWeights() {
        WhisperEncoder encoder = tiny();
        var missing = weights(encoder);
        missing.remove("layers.1.fc1.weight");
        assertThrows(IllegalArgumentException.class, () -> encoder.loadWeights(missing));

        var unexpected = weights(encoder);
        unexpected.put("layers.2.fc1.weight", Tensor.of(new float[1], 1));
        assertThrows(IllegalArgumentException.class, () -> encoder.loadWeights(unexpected));

        var misshapen = weights(encoder);
        misshapen.put("layer_norm.weight", Tensor.of(new float[1], 1)); // would broadcast
        assertThrows(IllegalArgumentException.class, () -> encoder.loadWeights(misshapen));
    }

    @Test
    public void testForwardRejectsOtherShapes() {
        WhisperEncoder encoder = tiny();
        assertThrows(IllegalArgumentException.class, () -> encoder.forward(Tensor.of(new float[4 * 10], 1, 4, 10)));
    }

    /**
     * Compares the output for the reference clips with that of transformers.
     * Needs {@code model/whisper} as written by {@code deep/tools/whisper_reference.py}.
     */
    @Test
    @Tag("integration")
    public void testMatchesTransformers() throws IOException {
        Path root = Path.of("model/whisper");
        Assumptions.assumeTrue(Files.isDirectory(root.resolve("reference")), "model/whisper/reference is not found");
        Device device = Device.preferredDevice();
        Assumptions.assumeTrue(device.isCUDA(), "needs a GPU");

        // The reference ran in float32; float16 is what serving will use. The mean is the real check. Single
        // outputs are unstable: in transformers itself, noise of 1e-6 (relative) on the features moves them by up
        // to 0.2 on these clips, and their magnitude reaches 20.
        check(root, device, ScalarType.Float, true, 0.5, 1e-4);
        // In float16 transformers itself is off by up to 14 on single outputs (mean up to 7e-3).
        check(root, device, ScalarType.Half, true, 20, 1e-2);
        // End to end, from the audio.
        check(root, device, ScalarType.Float, false, 1.0, 1e-3);
    }

    /**
     * Encodes every reference window.
     *
     * @param referenceFeatures whether to use the features of transformers instead of {@link LogMelSpectrogram}.
     * @param maxTolerance the largest accepted difference of any output.
     * @param meanTolerance the largest accepted mean difference of a window.
     */
    private static void check(Path root, Device device, ScalarType dtype, boolean referenceFeatures,
                              double maxTolerance, double meanTolerance) throws IOException {
        List<Path> references;
        try (var files = Files.list(root.resolve("reference"))) {
            references = files.filter(f -> f.toString().endsWith(".safetensors")).sorted().toList();
        }
        assertFalse(references.isEmpty());

        WhisperEncoder encoder = WhisperEncoder.load(root.resolve("large-v3/model.safetensors"), "model.encoder.",
                WhisperEncoder.Config.largeV3(), device, dtype);
        double worst = 0, worstMean = 0;
        try (var mel = new LogMelSpectrogram(128, device)) {
            for (Path file : references) {
                String name = file.getFileName().toString().replace(".safetensors", "");
                float[] pcm = WavAudio.read(root.resolve("audio").resolve(name + ".wav"), LogMelSpectrogram.SAMPLE_RATE);
                var tensors = SafeTensors.read(file.toString(), Device.CPU()).tensors();
                for (int w = 0; tensors.containsKey("encoder." + w); w++) {
                    float[] expected = tensors.get("encoder." + w).floatArray();
                    try (Tensor features = referenceFeatures
                                 ? tensors.get("features." + w).to(device)
                                 : mel.apply(pcm, w * LogMelSpectrogram.WINDOW_SAMPLES);
                         Tensor batch = features.reshape(1, 128, LogMelSpectrogram.FRAMES);
                         Tensor output = encoder.forward(batch);
                         Tensor full = output.to(ScalarType.Float);
                         Tensor host = full.to(Device.CPU())) {
                        float[] actual = host.floatArray();
                        assertEquals(expected.length, actual.length);
                        double sum = 0;
                        for (int i = 0; i < expected.length; i++) {
                            double difference = Math.abs(expected[i] - actual[i]);
                            worst = Math.max(worst, difference);
                            sum += difference;
                        }
                        worstMean = Math.max(worstMean, sum / expected.length);
                    }
                }
                tensors.values().forEach(Tensor::close);
            }
        }
        String label = dtype + (referenceFeatures ? " on reference features" : " from audio");
        System.out.printf("encoder %s: max difference %.2e, worst mean %.2e%n", label, worst, worstMean);
        assertTrue(worst < maxTolerance, label + " max difference " + worst);
        assertTrue(worstMean < meanTolerance, label + " mean difference " + worstMean);
    }
}
