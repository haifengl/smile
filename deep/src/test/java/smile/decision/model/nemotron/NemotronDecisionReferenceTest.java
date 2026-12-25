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
package smile.decision.model.nemotron;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.decision.Answer;
import smile.decision.DecisionModel;
import smile.decision.Question;
import smile.deep.tensor.Device;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares reads, label logits and answers with those of transformers, as
 * written by {@code deep/tools/nemotron_decision_reference.py}. Needs the
 * checkpoint in {@code model/decision/nemotron}; the tokens need only its
 * tokenizer and JSON files.
 */
@Tag("integration")
public class NemotronDecisionReferenceTest {
    private static final Path CHECKPOINT = Path.of("model/decision/nemotron");
    /** One bfloat16 step separates two attention backends of transformers; the reads are longer here. */
    private static final float LOGIT_TOLERANCE = 0.25f;

    private record Case(String label, Object state, List<Question> questions, DecisionModel.Layout layout,
                        JsonNode reads, JsonNode answers) {
    }

    @SuppressWarnings("unchecked")
    private static List<Case> cases() throws IOException {
        var mapper = new ObjectMapper();
        List<Case> cases = new ArrayList<>();
        try (var in = NemotronDecisionReferenceTest.class.getResourceAsStream(
                "/smile/decision/nemotron-reference.json")) {
            for (JsonNode record : mapper.readTree(in)) {
                var request = (Map<String, Object>) expand(mapper.readValue(record.get("request").asString(),
                        Object.class));
                var questions = ((Map<String, Object>) request.get("questions")).entrySet().stream()
                        .map(e -> Question.of(e.getKey(), e.getValue())).toList();
                String layout = record.get("layout").asString();
                cases.add(new Case(record.get("name").asString() + " " + layout, request.get("state"), questions,
                        DecisionModel.Layout.of(layout), record.get("reads"), record.get("answers")));
            }
        }
        return cases;
    }

    /** Expands the repeated text that keeps the long cases small. */
    private static Object expand(Object value) {
        if (value instanceof Map<?, ?> map) {
            if (map.containsKey("$repeat")) {
                String unit = (String) map.get("$repeat");
                var text = new StringBuilder();
                for (int i = 0; i < (Integer) map.get("$times"); i++) {
                    text.append(unit.replace("#", Integer.toString(i)));
                }
                return text.toString();
            }
            Map<Object, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(k, expand(v)));
            return result;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(NemotronDecisionReferenceTest::expand).collect(Collectors.toList());
        }
        return value;
    }

    private static int[] ints(JsonNode array) {
        int[] values = new int[array.size()];
        Arrays.setAll(values, i -> array.get(i).asInt());
        return values;
    }

    private static String sha256(int[] ids) throws NoSuchAlgorithmException {
        String text = Arrays.stream(ids).mapToObj(Integer::toString).collect(Collectors.joining(","));
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    public void testReadsMatchTransformers() throws Exception {
        Assumptions.assumeTrue(Files.isRegularFile(CHECKPOINT.resolve("tokenizer.json")),
                CHECKPOINT + " is not found");
        try (var model = NemotronDecision.tokenizerOnly(CHECKPOINT)) {
            for (Case c : cases()) {
                var reads = model.reads(c.state(), c.questions(), c.layout());
                assertEquals(c.reads().size(), reads.size(), c.label());
                for (int i = 0; i < reads.size(); i++) {
                    var read = reads.get(i);
                    JsonNode expected = c.reads().get(i);
                    if (expected.has("ids")) {
                        assertArrayEquals(ints(expected.get("ids")), read.ids(), c.label());
                    }
                    assertEquals(expected.get("length").asInt(), read.ids().length, c.label());
                    assertEquals(expected.get("sha256").asString(), sha256(read.ids()), c.label());
                    assertArrayEquals(ints(expected.get("marks")), read.marks(), c.label());
                    for (int q = 0; q < read.questions().size(); q++) {
                        assertArrayEquals(ints(expected.get("candidates").get(q)),
                                model.candidates(c.questions().get(read.questions().get(q))), c.label());
                    }
                }
            }
        }
    }

    @Test
    public void testAnswersMatchTransformers() throws IOException {
        Assumptions.assumeTrue(Files.isRegularFile(CHECKPOINT.resolve("model.safetensors.index.json")),
                CHECKPOINT + " has no weights");
        try (var model = NemotronDecision.load(CHECKPOINT, Device.preferredDevice())) {
            float worst = 0;
            float worstAlone = 0;
            for (Case c : cases()) {
                var reads = model.reads(c.state(), c.questions(), c.layout());
                model.setMaxBatchTokens(32768);
                float[][] logits = model.logits(c.questions(), reads);
                // Each read in its own pass.
                model.setMaxBatchTokens(1);
                float[][] alone = model.logits(c.questions(), reads);
                int q = 0;
                for (JsonNode read : c.reads()) {
                    for (JsonNode expected : read.get("logits")) {
                        for (int i = 0; i < expected.size(); i++) {
                            float value = (float) expected.get(i).asDouble();
                            worst = Math.max(worst, Math.abs(value - logits[q][i]));
                            worstAlone = Math.max(worstAlone, Math.abs(alone[q][i] - logits[q][i]));
                            assertEquals(value, logits[q][i], LOGIT_TOLERANCE, c.label() + " question " + q);
                        }
                        q++;
                    }
                }
                assertEquals(c.questions().size(), q, c.label());

                var decision = model.decide(c.state(), c.questions(), c.layout());
                for (Question question : c.questions()) {
                    JsonNode expected = c.answers().get(question.name());
                    Answer answer = decision.answers().get(question.name());
                    String label = c.label() + " " + question.type();
                    switch (answer) {
                        case Answer.Noul noul -> assertEquals(expected.get("noul").asDouble(), noul.noul(), 0.05, label);
                        case Answer.Choice choice -> assertProbabilities(expected, choice.probabilities(), label);
                        case Answer.Score score -> assertProbabilities(expected, score.probabilities(), label);
                    }
                }
            }
            System.out.printf("largest logit difference from transformers %.4f, batched and alone %.4f%n",
                    worst, worstAlone);
        }
    }

    private static void assertProbabilities(JsonNode expected, Map<String, Double> actual, String label) {
        actual.forEach((option, p) ->
                assertEquals(expected.get("probabilities").get(option).asDouble(), p, 0.05, label));
    }
}
