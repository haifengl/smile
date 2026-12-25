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
package smile.ocr.model.minicpmocr;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.TextPart;
import smile.llm.engine.GenerationRequest;
import smile.llm.engine.InferenceEngine;
import smile.llm.model.qwen.Qwen;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares MiniCPM-OCR with the outputs of {@code transformers} recorded by
 * {@code deep/tools/minicpmocr_reference.py}. It needs a GPU.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class MiniCPMOcrReferenceTest {
    private static final Path ROOT = Path.of("model/ocr");
    private final List<JsonNode> cases = new ArrayList<>();
    private Qwen model;

    @BeforeAll
    public void load() throws IOException {
        Path file = ROOT.resolve("reference/cases.jsonl");
        Assumptions.assumeTrue(Files.isRegularFile(file), "model/ocr/reference is not found");
        Assumptions.assumeTrue(Device.CUDA().isCUDA() && smile.deep.tensor.Tensor.isBF16Supported(), "needs a GPU");
        var mapper = new ObjectMapper();
        for (String line : Files.readAllLines(file)) {
            cases.add(mapper.readTree(line));
        }
        model = MiniCPMOcr.build(ROOT.resolve("MiniCPM-OCR-1.0").toString(), 4, 8192, (byte) 0, 0.8, null, 16, 0);
    }

    @AfterAll
    public void close() {
        if (model != null) model.close();
    }

    private Message[] dialog(JsonNode c) throws IOException {
        Path image = ROOT.resolve("reference").resolve(c.path("file").asString());
        String url = "data:image/png;base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(image));
        return new Message[] {Message.user(new ImageUrlPart(url), new TextPart(c.path("prompt").asString()))};
    }

    private static int[] ints(JsonNode array) {
        int[] values = new int[array.size()];
        for (int i = 0; i < values.length; i++) values[i] = array.get(i).asInt();
        return values;
    }

    private static float[] reference(String name, String tensor) throws IOException {
        var tensors = SafeTensors.read(ROOT.resolve("reference/" + name + ".safetensors").toString(),
                Device.CPU(), List.of(tensor)).tensors();
        try (Tensor t = tensors.get(tensor)) {
            return t.floatArray();
        }
    }

    @Test
    public void testPromptAndPixels() throws IOException {
        for (JsonNode c : cases) {
            String name = c.path("name").asString();
            var prompt = model.processMultimodal(dialog(c), null);
            assertArrayEquals(ints(c.path("ids")), prompt.inputIds(), name);
            float[] expected = reference(name, "pixel_values");
            // The reference packs the patches side by side: [1, 3, 14, patches * 14].
            float[] actual = prompt.pixelValues().floatArray();
            assertEquals(expected.length, actual.length, name);
            int patches = actual.length / 588;
            double worst = 0;
            double total = 0;
            for (int p = 0, at = 0; p < patches; p++) {
                for (int channel = 0; channel < 3; channel++) {
                    for (int y = 0; y < 14; y++) {
                        for (int x = 0; x < 14; x++, at++) {
                            double diff = Math.abs(actual[at]
                                    - expected[(channel * 14 + y) * patches * 14 + p * 14 + x]) * 127.5;
                            worst = Math.max(worst, diff);
                            total += diff;
                        }
                    }
                }
            }
            System.out.printf("%-8s pixels: mean %.5f, max %.2f of 255%n", name, total / actual.length, worst);
            // JPEG decoders differ by a few levels; PNG must match.
            boolean jpeg = c.path("file").asString().endsWith(".jpg");
            assertTrue(worst <= (jpeg ? 8 : 0.01), name + ": pixels differ by " + worst);
        }
    }

    @Test
    public void testVisionFeatures() throws IOException {
        // float32 against float32 shows that the tower is right; bfloat16 sums differ more.
        for (var dtype : List.of(ScalarType.Float, ScalarType.BFloat16)) {
            boolean exact = dtype == ScalarType.Float;
            try (var tower = new VisionTower(ROOT.resolve("MiniCPM-OCR-1.0/model.safetensors").toString(),
                    1024, Device.CUDA(), dtype)) {
                double worst = 1;
                for (JsonNode c : cases) {
                    var prompt = model.processMultimodal(dialog(c), null);
                    int[][] grids = prompt.imageGridThw();
                    int[][] sizes = new int[grids.length][];
                    for (int i = 0; i < grids.length; i++) sizes[i] = new int[] {grids[i][1], grids[i][2]};
                    float[] actual;
                    try (Tensor features = tower.forward(prompt.pixelValues(), sizes);
                         Tensor values = features.to(ScalarType.Float);
                         Tensor host = values.to(Device.CPU())) {
                        actual = host.floatArray();
                    }
                    double cosine = cosine(actual,
                            reference(c.path("name").asString(), exact ? "features.f32" : "features.bf16"));
                    worst = Math.min(worst, cosine);
                    System.out.printf("%s %-8s features %.6f%n", dtype, c.path("name").asString(), cosine);
                }
                System.out.printf("%s features: lowest cosine %.6f%n", dtype, worst);
                assertTrue(worst > (exact ? 0.99999 : 0.995), dtype + " " + worst);
            }
        }
    }

    private static double cosine(float[] x, float[] y) {
        assertEquals(y.length, x.length);
        double dot = 0, a = 0, b = 0;
        for (int i = 0; i < x.length; i++) {
            dot += (double) x[i] * y[i];
            a += (double) x[i] * x[i];
            b += (double) y[i] * y[i];
        }
        return dot / Math.sqrt(a * b);
    }

    @Test
    public void testGreedyText() throws Exception {
        int exact = 0;
        try (var engine = new InferenceEngine(model, 4, 4, 8192, 120_000, 0)) {
            for (JsonNode c : cases) {
                var request = GenerationRequest.ofMultimodal(model.processMultimodal(dialog(c), null),
                        1024, 0.0, 1.0, false, 0, null, null, false, 0);
                String actual = engine.submit(request).future().get().content().strip();
                String expected = c.path("answer").asString().strip();
                boolean same = actual.equals(expected);
                if (same) exact++;
                System.out.printf("%-8s %s%s%n", c.path("name").asString(), same ? "same" : "DIFFERS: ",
                        same ? "" : actual + "\n         expected: " + expected);
            }
        }
        System.out.println(exact + " of " + cases.size() + " answers identical");
        assertTrue(exact >= cases.size() - 2);
    }
}
