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
package smile.rerank.model.qwen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import smile.deep.tensor.Device;
import smile.rerank.RerankModel;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Compares the reranker with {@code transformers}, see
 * {@code deep/tools/qwen3_rerank_reference.py}. It needs the checkpoints in
 * {@code model/rerank/0.6B}, {@code 4B} and {@code 8B}; the reads need only the
 * tokenizer of 0.6B.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class Qwen3RerankerReferenceTest {
    private static final Path MODELS = Path.of("model/rerank");

    private final JsonNode reference;

    Qwen3RerankerReferenceTest() throws IOException {
        try (var in = getClass().getResourceAsStream("/smile/rerank/qwen3-reference.json")) {
            reference = new ObjectMapper().readTree(in);
        }
    }

    private static String expand(JsonNode node) {
        if (node.isString()) {
            return node.asString();
        }
        String text = node.path("$repeat").asString();
        return IntStream.range(0, node.path("$times").asInt())
                .mapToObj(i -> text.replace("#", String.valueOf(i)))
                .collect(Collectors.joining());
    }

    private static List<int[]> reads(Qwen3Reranker model, JsonNode test) {
        List<String> documents = new ArrayList<>();
        test.path("documents").forEach(d -> documents.add(expand(d)));
        var options = new RerankModel.Options(test.path("instruction").isString()
                ? test.path("instruction").asString() : null, test.path("max_document_tokens").asInt(0));
        return model.reads(test.path("query").asString(), documents, options);
    }

    private static String sha256(int[] ids) throws NoSuchAlgorithmException {
        String text = IntStream.of(ids).mapToObj(Integer::toString).collect(Collectors.joining(","));
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void testReadsEqualTransformers() throws Exception {
        Path directory = MODELS.resolve("0.6B");
        assumeTrue(Files.isRegularFile(directory.resolve("tokenizer.json")), "No tokenizer in " + directory);
        var model = Qwen3Reranker.tokenizerOnly(directory);
        for (JsonNode test : reference.path("cases")) {
            List<int[]> reads = reads(model, test);
            for (int i = 0; i < reads.size(); i++) {
                String where = test.path("name").asString() + " document " + i;
                assertEquals(test.path("tokens").get(i).asInt(), reads.get(i).length, where);
                assertEquals(test.path("sha256").get(i).asString(), sha256(reads.get(i)), where);
            }
        }
    }

    @Test
    public void testScoresAreThoseOfTransformers() throws Exception {
        boolean any = false;
        for (var size : reference.path("scores").properties()) {
            Path directory = MODELS.resolve(size.getKey());
            if (!Files.isRegularFile(directory.resolve("config.json")) || !hasWeights(directory)) {
                continue;
            }
            any = true;
            try (var model = Qwen3Reranker.load(directory, Device.preferredDevice())) {
                double largest = 0;
                double probability = 0;
                double batching = 0;
                for (JsonNode test : reference.path("cases")) {
                    List<int[]> reads = reads(model, test);
                    model.setMaxBatchTokens(1);
                    float[] alone = model.margins(reads);
                    model.setMaxBatchTokens(32768);
                    float[] together = model.margins(reads);
                    JsonNode expected = size.getValue().path(test.path("name").asString());
                    for (int i = 0; i < alone.length; i++) {
                        double want = expected.get(i).asDouble();
                        for (float got : new float[] {alone[i], together[i]}) {
                            largest = Math.max(largest, Math.abs(got - want));
                            probability = Math.max(probability, Math.abs(sigmoid(got) - sigmoid(want)));
                        }
                        batching = Math.max(batching, Math.abs(alone[i] - together[i]));
                    }
                }
                System.out.printf("%s: largest margin difference from transformers %.4f (probability %.4f), "
                        + "batched against alone %.4f%n", size.getKey(), largest, probability, batching);
                assertTrue(largest <= 0.5, size.getKey() + " margin difference " + largest);
                assertTrue(probability <= 0.05, size.getKey() + " probability difference " + probability);
                assertTrue(batching <= 0.5, size.getKey() + " batching difference " + batching);
            }
        }
        assumeTrue(any, "No checkpoint with weights in " + MODELS);
    }

    private static boolean hasWeights(Path directory) {
        return Files.isRegularFile(directory.resolve("model.safetensors"))
                || Files.isRegularFile(directory.resolve("model.safetensors.index.json"));
    }

    private static double sigmoid(double x) {
        return 1 / (1 + Math.exp(-x));
    }
}
