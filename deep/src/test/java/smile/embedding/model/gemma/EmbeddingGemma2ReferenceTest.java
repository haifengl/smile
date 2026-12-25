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
package smile.embedding.model.gemma;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.embedding.EmbeddingModel;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares vectors with those of transformers. Needs {@code model/embedding} as
 * written by {@code deep/tools/embeddinggemma_reference.py}.
 */
@Tag("integration")
public class EmbeddingGemma2ReferenceTest {
    private static final Path ROOT = Path.of("model/embedding");

    private static Map<String, int[]> cases() throws IOException {
        Path file = ROOT.resolve("reference/cases.jsonl");
        Assumptions.assumeTrue(Files.isRegularFile(file), "model/embedding/reference is not found");
        var mapper = new ObjectMapper();
        var cases = new LinkedHashMap<String, int[]>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            JsonNode c = mapper.readTree(line);
            int[] ids = new int[c.get("ids").size()];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = c.get("ids").get(i).asInt();
            }
            cases.put(c.get("name").asString(), ids);
        }
        return cases;
    }

    private static EmbeddingGemma2 load(ScalarType dtype) throws IOException {
        Device device = Device.preferredDevice();
        return EmbeddingGemma2.load(ROOT.resolve("embeddinggemma-2"), device, dtype);
    }

    private static double dot(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    @ParameterizedTest
    @CsvSource({"BFloat16, bf16", "Float, f32"})
    public void testVectorsMatchTransformers(ScalarType dtype, String tag) throws IOException {
        var cases = cases();
        var tensors = SafeTensors.read(ROOT.resolve("reference/vectors.safetensors").toString(), Device.CPU()).tensors();
        try (var model = load(dtype)) {
            // Each alone.
            var alone = new LinkedHashMap<String, float[]>();
            double lowest = 1;
            for (var entry : cases.entrySet()) {
                float[] vector = model.embed(new int[][] {entry.getValue()})[0];
                float[] expected = tensors.get(tag + "." + entry.getKey()).floatArray();
                double cosine = dot(vector, expected);
                assertEquals(1, dot(vector, vector), 1e-4, entry.getKey());
                assertTrue(cosine >= 0.999, entry.getKey() + ": cosine " + cosine);
                for (int d : model.supportedDimensions()) {
                    double cut = dot(EmbeddingModel.truncate(vector, d), EmbeddingModel.truncate(expected, d));
                    assertTrue(cut >= 0.999, entry.getKey() + " cut to " + d + ": cosine " + cut);
                }
                lowest = Math.min(lowest, cosine);
                alone.put(entry.getKey(), vector);
            }

            // All together, so that short inputs are padded to long ones.
            model.setMaxBatchTokens(40000);
            float[][] together = model.embed(cases.values().toArray(int[][]::new));
            double lowestBatched = 1;
            int i = 0;
            for (var entry : cases.entrySet()) {
                double cosine = dot(together[i++], alone.get(entry.getKey()));
                // Padding changes the attention kernel, which shows in bfloat16 only.
                double gate = dtype == ScalarType.Float ? 0.99999 : 0.999;
                assertTrue(cosine >= gate, entry.getKey() + " batched: cosine " + cosine);
                lowestBatched = Math.min(lowestBatched, cosine);
            }
            System.out.printf("EmbeddingGemma 2 %s: %d cases, lowest cosine to transformers %.6f, batched to alone %.6f%n",
                    tag, cases.size(), lowest, lowestBatched);
        } finally {
            tensors.values().forEach(Tensor::close);
        }
    }

    @Test
    public void testLayerStatesMatchTransformers() throws IOException {
        var cases = cases();
        var tensors = SafeTensors.read(ROOT.resolve("reference/vectors.safetensors").toString(), Device.CPU()).tensors();
        try (var model = load(ScalarType.Float)) {
            for (String name : List.of("short", "long")) {
                var errors = new ArrayList<Double>();
                model.forward(new int[][] {cases.get(name)}, (layer, state) -> {
                    float[] actual = state.to(Device.CPU()).floatArray();
                    float[] expected = tensors.get("f32." + name + ".layer" + layer).floatArray();
                    assertEquals(expected.length, actual.length);
                    double difference = 0;
                    double size = 0;
                    for (int i = 0; i < actual.length; i++) {
                        difference += (actual[i] - expected[i]) * (double) (actual[i] - expected[i]);
                        size += expected[i] * (double) expected[i];
                    }
                    errors.add(Math.sqrt(difference / size));
                });
                System.out.println("EmbeddingGemma 2 " + name + " relative error by layer: " + errors);
                assertEquals(24, errors.size());
                assertTrue(errors.stream().allMatch(e -> e < 1e-3), name + " " + errors);
            }
        } finally {
            tensors.values().forEach(Tensor::close);
        }
    }
}
