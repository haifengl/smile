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
package smile.asr.model.whisper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.asr.TranscriptionOptions;
import smile.asr.audio.LogMelSpectrogram;
import smile.asr.audio.WavAudio;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares large-v3 with transformers on the reference clips and reports the
 * latency. Needs {@code model/whisper} as written by
 * {@code deep/tools/whisper_reference.py}.
 */
@Tag("integration")
public class WhisperModelReferenceTest {
    private static final Path ROOT = Path.of("model/whisper");

    @Test
    public void testEveryTensorOfTheCheckpointIsLoaded() throws IOException {
        Path weights = ROOT.resolve("large-v3/model.safetensors");
        Assumptions.assumeTrue(Files.isRegularFile(weights), "large-v3 is not found");
        // Each part loads all tensors of its prefix and rejects missing and unexpected ones.
        for (String name : SafeTensors.listTensors(weights.toString())) {
            assertTrue(name.startsWith("model.encoder.") || name.startsWith("model.decoder."), name);
        }
    }

    @Test
    public void testFloatMatchesTransformers() throws IOException {
        check(ScalarType.Float);
    }

    @Test
    public void testHalfMatchesTransformers() throws IOException {
        check(ScalarType.Half);
    }

    @Test
    public void testRecordingsTogetherAsAlone() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(ROOT.resolve("audio")), "model/whisper/audio is not found");
        Assumptions.assumeTrue(Device.preferredDevice().isCUDA(), "needs a GPU");

        // Short and long recordings, with and without a language, a prompt and timestamps.
        List<float[]> recordings = new ArrayList<>();
        List<TranscriptionOptions> options = new ArrayList<>();
        for (String name : List.of("en_0", "fr_long", "zh_0", "en_long", "ja_1", "fr_0", "zh_1", "en_1", "ja_0", "fr_1")) {
            recordings.add(WavAudio.read(ROOT.resolve("audio/" + name + ".wav"), LogMelSpectrogram.SAMPLE_RATE));
            int i = options.size();
            options.add(new TranscriptionOptions(i % 2 == 0 ? name.substring(0, 2) : null,
                    i % 3 == 2 ? "SMILE, Envoy" : null, i % 4 == 1));
        }
        try (var model = WhisperModel.load(ROOT.resolve("large-v3"), Device.preferredDevice(), ScalarType.Half)) {
            var together = model.transcribe(recordings, options);
            for (int i = 0; i < recordings.size(); i++) {
                assertEquals(model.transcribe(recordings.get(i), options.get(i)), together.get(i), "recording " + i);
            }
        }
    }

    private static void check(ScalarType dtype) throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(ROOT.resolve("reference")), "model/whisper/reference is not found");
        Device device = Device.preferredDevice();
        Assumptions.assumeTrue(device.isCUDA(), "needs a GPU");

        JsonNode index = new ObjectMapper().readTree(ROOT.resolve("reference/index.json").toFile());
        StringBuilder mismatches = new StringBuilder();
        try (var model = WhisperModel.load(ROOT.resolve("large-v3"), device, dtype)) {
            double worst = 0, worstMean = 0;
            int compared = 0;
            for (JsonNode clip : index) {
                String name = clip.path("name").asString();
                var tensors = SafeTensors.read(ROOT.resolve("reference/" + name + ".safetensors").toString(),
                        Device.CPU()).tensors();
                float[] expected = tensors.get("logits.first").floatArray();
                int[] prompt = ints(clip.path("prompt_ids"));
                try (Tensor audio = tensors.get("encoder.0").unsqueeze(0).to(device);
                     var cache = model.decoder().newCache(audio);
                     Tensor logits = model.decoder().forward(new int[][] {prompt}, cache)) {
                    float[] actual = WhisperModel.toArray(logits);
                    assertEquals(expected.length, actual.length);
                    double sum = 0;
                    for (int i = 0; i < expected.length; i++) {
                        double difference = Math.abs(expected[i] - actual[i]);
                        worst = Math.max(worst, difference);
                        sum += difference;
                    }
                    worstMean = Math.max(worstMean, sum / expected.length);
                }
                tensors.values().forEach(Tensor::close);

                float[] pcm = WavAudio.read(ROOT.resolve("audio/" + name + ".wav"), LogMelSpectrogram.SAMPLE_RATE);
                if (pcm.length > LogMelSpectrogram.WINDOW_SAMPLES) continue;
                for (boolean timestamps : List.of(false, true)) {
                    JsonNode reference = clip.path(timestamps ? "timestamps" : "plain");
                    int[] start = model.config().startTokens(clip.path("language").asString(),
                            WhisperGenerationConfig.Task.TRANSCRIBE, timestamps, new int[0]);
                    run(model, pcm, start); // warm up
                    Run run = run(model, pcm, start);
                    System.out.printf("%s %-5s %-10s audio %4.1f s: encode %4.0f ms, decode %4.0f ms, "
                                    + "%d tokens, %.1f ms/token%n",
                            dtype, name, timestamps ? "timestamps" : "plain", pcm.length / 16000.0, run.encodeMillis,
                            run.decodeMillis, run.tokens.length, run.decodeMillis / (run.tokens.length + 1));
                    compared++;
                    int[] ids = ints(reference.path("ids"));
                    String text = model.tokenizer().decode(run.tokens);
                    if (!java.util.Arrays.equals(ids, run.tokens) || !reference.path("text").asString().equals(text)) {
                        mismatches.append("\n").append(name).append(timestamps ? " timestamps" : " plain")
                                .append("\n  expected ").append(reference.path("text").asString())
                                .append("\n  actual   ").append(text);
                    }
                }
            }
            System.out.printf("%s logits: max difference %.2e, worst mean %.2e; %d greedy decodes%n",
                    dtype, worst, worstMean, compared);
            assertTrue(compared > 0);
            assertEquals("", mismatches.toString());
        }
    }

    private record Run(int[] tokens, double encodeMillis, double decodeMillis) { }

    private static Run run(WhisperModel model, float[] pcm, int[] start) {
        long begin = System.nanoTime();
        try (Tensor audio = model.encode(pcm, 0);
             Tensor first = audio.narrow(1, 0, 1)) {
            WhisperModel.toArray(first); // waits for the GPU
            long encoded = System.nanoTime();
            int[] tokens = model.decode(audio, start);
            long decoded = System.nanoTime();
            return new Run(tokens, (encoded - begin) / 1e6, (decoded - encoded) / 1e6);
        }
    }

    private static int[] ints(JsonNode array) {
        int[] values = new int[array.size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = array.get(i).asInt();
        }
        return values;
    }
}
