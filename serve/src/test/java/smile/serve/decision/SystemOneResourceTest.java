/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.serve.decision;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import smile.decision.Answer;
import smile.decision.DecisionModel;
import smile.decision.Question;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.*;

/** The HTTP side of decisions, with a model that answers without a neural network. */
@QuarkusTest
public class SystemOneResourceTest {
    private static final String URL = "/v1/systemone";
    private static final String QUESTIONS = """
            "questions": {
              "team": {"type": "choice", "instructions": "Who?", "criteria": {"billing": null, "ops": "outages"}},
              "urgent": {"type": "noul", "instructions": "Urgent?"},
              "severity": {"type": "score", "criteria": ["low", "mid", "high"]}
            }""";

    @Inject
    DecisionService service;

    private final List<Object> states = new CopyOnWriteArrayList<>();
    private final List<DecisionModel.Layout> layouts = new CopyOnWriteArrayList<>();

    /** Gives the last option of each question three quarters of the probability. */
    private class FakeModel implements DecisionModel {
        @Override
        public String name() {
            return "fake";
        }

        @Override
        public int maxInputTokens() {
            return 100;
        }

        @Override
        public void setMaxInputTokens(int tokens) {
        }

        @Override
        public void setMaxRequestTokens(int tokens) {
        }

        @Override
        public Decision decide(Object state, List<Question> questions, Layout layout) {
            if ("long".equals(state)) throw new IllegalArgumentException("team: 101 tokens exceed the limit");
            states.add(state);
            layouts.add(layout);
            Map<String, Answer> answers = new LinkedHashMap<>();
            for (Question question : questions) {
                int n = question.options().size();
                double[] p = new double[n];
                java.util.Arrays.fill(p, 0.25 / (n - 1));
                p[n - 1] = 0.75;
                answers.put(question.name(), Answer.of(question, p));
            }
            return new Decision(answers, 10 * questions.size(), questions.size());
        }

        @Override
        public void close() {
        }
    }

    @BeforeEach
    public void setUp() {
        service.use(new FakeModel(), "fake-decision");
    }

    private static ValidatableResponse post(String body) {
        return given().contentType("application/json").body(body).when().post(URL).then();
    }

    @Test
    public void testAnswers() {
        post("{\"model\": \"fake-decision\", \"state\": {\"b\": 1.0, \"a\": [2]}, " + QUESTIONS + "}")
                .statusCode(200)
                .body("id", startsWith("decision-"))
                .body("object", equalTo("structured_decision"))
                .body("model", equalTo("fake-decision"))
                .body("answers.team.type", equalTo("choice"))
                .body("answers.team.choice", equalTo("ops"))
                .body("answers.team.confidence", equalTo(0.5f))
                .body("answers.team.probabilities.billing", equalTo(0.25f))
                .body("answers.urgent.noul", equalTo(0.75f))
                .body("answers.severity.legend.'2'", equalTo("high"))
                .body("usage.input_tokens", equalTo(30))
                .body("usage.output_tokens", equalTo(3));
        // The order of the keys goes into the prompt, so it is kept.
        assertEquals("{b=1.0, a=[2]}", states.getLast().toString());
        assertEquals(DecisionModel.Layout.STATE_SEES_OWN_QUESTION, layouts.getLast());
    }

    @Test
    public void testAcceptedFields() {
        post("{\"state\": \"s\", \"priority\": 1, \"cache_salt\": \"x\", \"request_id\": \"r\", \"assets\": {}, "
                + "\"joint\": false, \"read_kwargs\": {\"decision_attention_layout\": \"state_sees_no_questions\"}, "
                + QUESTIONS + "}").statusCode(200);
        assertEquals(DecisionModel.Layout.STATE_SEES_NO_QUESTIONS, layouts.getLast());
    }

    @Test
    public void testRefusedRequests() {
        post("{\"model\": \"other\", \"state\": \"s\", " + QUESTIONS + "}").statusCode(404);
        for (String field : List.of("\"instructions\": \"x\"", "\"chat_template_kwargs\": {}", "\"images\": []",
                "\"audio\": []", "\"videos\": []", "\"joint\": true", "\"assets\": {\"a\": 1}", "\"temperature\": 1",
                "\"read_kwargs\": {\"other\": 1}",
                "\"read_kwargs\": {\"decision_attention_layout\": \"state_sees_all_questions\"}")) {
            post("{\"state\": \"s\", " + field + ", " + QUESTIONS + "}")
                    .statusCode(400).body("error.type", equalTo("invalid_request_error"));
        }
        for (String body : List.of("[]", "not json", "{" + QUESTIONS + "}", "{\"state\": 1, " + QUESTIONS + "}",
                "{\"state\": \"s\"}", "{\"state\": \"s\", \"questions\": {}}",
                "{\"state\": \"s\", \"questions\": {\"q\": {\"type\": \"box\"}}}",
                "{\"state\": \"s\", \"questions\": {\"\": {\"type\": \"noul\"}}}")) {
            post(body).statusCode(400);
        }
        post("{\"state\": \"long\", " + QUESTIONS + "}")
                .statusCode(400).body("error.message", containsString("team: 101 tokens"));
        assertTrue(states.isEmpty());
    }

    @Test
    public void testModelIsListed() {
        given().when().get("/v1/models").then().statusCode(200).body("data.id", hasItem("fake-decision"));
    }
}
