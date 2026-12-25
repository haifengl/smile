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

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import io.quarkus.arc.profile.UnlessBuildProfile;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import smile.decision.Answer;
import smile.decision.DecisionModel;
import smile.decision.Question;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * The System One decision API, {@code POST /v1/systemone}: a state and named
 * questions in, the probability of every allowed answer out. Requests are not
 * logged.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Path("/v1/systemone")
public class SystemOneResource {
    /** Fields of other servers that have no effect here. */
    private static final Set<String> IGNORED = Set.of("priority", "cache_salt", "request_id");

    @Inject
    DecisionService service;

    @Inject
    ObjectMapper objectMapper;

    /**
     * Answers the questions of a request.
     *
     * @param body the JSON request: {@code state}, {@code questions}, and optionally
     *             {@code model} and {@code read_kwargs}.
     * @return the response.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public Map<String, Object> decide(String body) {
        service.model();
        Map<?, ?> request = parse(body);
        DecisionModel.Layout layout = service.defaultLayout();
        Object state = null;
        Object questions = null;
        for (var field : request.entrySet()) {
            String name = (String) field.getKey();
            Object value = field.getValue();
            if (value == null || IGNORED.contains(name)) continue;
            switch (name) {
                case "model" -> {
                    if (!value.equals(service.modelName())) {
                        throw new NotFoundException("The model '" + value + "' does not exist");
                    }
                }
                case "state" -> state = value;
                case "questions" -> questions = value;
                case "read_kwargs" -> layout = layout(value, layout);
                case "assets" -> require(value instanceof Map<?, ?> map && map.isEmpty(),
                        "assets must be empty: only text is supported");
                case "joint" -> require(Boolean.FALSE.equals(value), "joint is not supported");
                default -> throw new BadRequestException("Unsupported field: " + name);
            }
        }
        require(state instanceof String || state instanceof Map<?, ?> || state instanceof List<?>,
                "state is required: a string, an object or an array");
        require(questions instanceof Map<?, ?> map && !map.isEmpty(), "questions is required: a non-empty object");

        DecisionModel.Decision decision;
        List<Question> asked = new ArrayList<>();
        try {
            ((Map<?, ?>) questions).forEach((name, question) -> asked.add(Question.of((String) name, question)));
            decision = service.decide(state, asked, layout);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }

        Map<String, Object> answers = new LinkedHashMap<>();
        decision.answers().forEach((name, answer) -> answers.put(name, json(answer)));
        var usage = new LinkedHashMap<String, Object>();
        usage.put("input_tokens", decision.inputTokens());
        // As vLLM: a read is one output.
        usage.put("output_tokens", decision.reads());
        var response = new LinkedHashMap<String, Object>();
        response.put("id", "decision-" + UUID.randomUUID().toString().replace("-", ""));
        response.put("object", "structured_decision");
        response.put("created", Instant.now().getEpochSecond());
        response.put("model", service.modelName());
        response.put("answers", answers);
        response.put("usage", usage);
        return response;
    }

    private Map<?, ?> parse(String body) {
        try {
            // Plain maps and numbers keep the order and the values that go into the prompt.
            if (objectMapper.readValue(body == null ? "" : body, Object.class) instanceof Map<?, ?> map) {
                return map;
            }
        } catch (JacksonException e) {
            // The same answer as for JSON that is not an object.
        }
        throw new BadRequestException("The request body must be a JSON object");
    }

    private static DecisionModel.Layout layout(Object value, DecisionModel.Layout layout) {
        require(value instanceof Map<?, ?>, "read_kwargs must be an object");
        for (var entry : ((Map<?, ?>) value).entrySet()) {
            require("decision_attention_layout".equals(entry.getKey()),
                    "Unsupported field of read_kwargs: " + entry.getKey());
            try {
                layout = DecisionModel.Layout.of(String.valueOf(entry.getValue()));
            } catch (IllegalArgumentException e) {
                throw new BadRequestException(e.getMessage());
            }
        }
        return layout;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new BadRequestException(message);
        }
    }

    private static Map<String, Object> json(Answer answer) {
        var json = new LinkedHashMap<String, Object>();
        switch (answer) {
            case Answer.Choice choice -> {
                json.put("type", "choice");
                json.put("choice", choice.choice());
                json.put("confidence", choice.confidence());
                json.put("probabilities", choice.probabilities());
            }
            case Answer.Noul noul -> {
                json.put("type", "noul");
                json.put("noul", noul.noul());
            }
            case Answer.Score score -> {
                json.put("type", "score");
                json.put("score", score.score());
                json.put("confidence", score.confidence());
                json.put("legend", score.legend());
                json.put("probabilities", score.probabilities());
            }
        }
        return json;
    }
}
