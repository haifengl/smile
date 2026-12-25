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
package smile.serve.embedding;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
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
import smile.embedding.EmbeddingModel;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The OpenAI-compatible embeddings API, {@code POST /v1/embeddings}. The server
 * adds no prompt to an input unless the request names one in the
 * {@code prompt_name} extension. Inputs are not logged.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Path("/v1/embeddings")
public class EmbeddingResource {
    /** The most inputs of a request. */
    static final int MAX_INPUTS = 2048;
    /** The most tokens of all inputs of a request. */
    static final int MAX_REQUEST_TOKENS = 300_000;

    @Inject
    EmbeddingService service;

    @Inject
    ObjectMapper objectMapper;

    /**
     * Embeds the inputs of a request.
     *
     * @param body the JSON request: {@code model}, {@code input} (a text, an array of texts,
     *             an array of token ids or an array of such arrays), and optionally
     *             {@code dimensions}, {@code encoding_format} ({@code float} or
     *             {@code base64}) and {@code prompt_name}.
     * @return the response.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public Map<String, Object> embed(String body) {
        EmbeddingModel model = service.model();
        JsonNode request = parse(body);

        String name = text(request, "model");
        if (name == null || name.isBlank()) {
            throw new BadRequestException("model is required");
        }
        if (!name.equals(service.modelName())) {
            throw new NotFoundException("The model '" + name + "' does not exist");
        }

        String format = text(request, "encoding_format");
        if (format != null && !format.equals("float") && !format.equals("base64")) {
            throw new BadRequestException("encoding_format must be float or base64");
        }
        int dimensions = dimensions(request.path("dimensions"), model);
        int[][] tokens = tokens(request.path("input"), prompt(request, model), model);
        float[][] vectors = service.embed(tokens);

        List<Map<String, Object>> data = new ArrayList<>();
        for (int i = 0; i < vectors.length; i++) {
            float[] vector = EmbeddingModel.truncate(vectors[i], dimensions);
            var item = new LinkedHashMap<String, Object>();
            item.put("object", "embedding");
            item.put("index", i);
            item.put("embedding", "base64".equals(format) ? base64(vector) : vector);
            data.add(item);
        }

        int total = 0;
        for (int[] input : tokens) {
            total += input.length;
        }
        var response = new LinkedHashMap<String, Object>();
        response.put("object", "list");
        response.put("data", data);
        response.put("model", name);
        response.put("usage", Map.of("prompt_tokens", total, "total_tokens", total));
        return response;
    }

    private JsonNode parse(String body) {
        try {
            JsonNode node = objectMapper.readTree(body == null ? "" : body);
            if (node.isObject()) return node;
        } catch (JacksonException e) {
            // The same answer as for JSON that is not an object.
        }
        throw new BadRequestException("The request body must be a JSON object");
    }

    private static String text(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isString()) {
            throw new BadRequestException(field + " must be a string");
        }
        return value.asString();
    }

    private static int dimensions(JsonNode value, EmbeddingModel model) {
        if (value.isMissingNode() || value.isNull()) return model.dimensions();
        if (value.isIntegralNumber() && value.canConvertToInt()
                && IntStream.of(model.supportedDimensions()).anyMatch(d -> d == value.intValue())) {
            return value.intValue();
        }
        throw new BadRequestException("dimensions must be one of "
                + java.util.Arrays.toString(model.supportedDimensions()));
    }

    /** The text that goes before each input, empty without {@code prompt_name}. */
    private static String prompt(JsonNode request, EmbeddingModel model) {
        String name = text(request, "prompt_name");
        if (name == null) return "";
        String prompt = model.prompts().get(name);
        if (prompt == null) {
            throw new BadRequestException("prompt_name must be one of "
                    + String.join(", ", model.prompts().keySet().stream().sorted().toList()));
        }
        return prompt;
    }

    /** Reads the four forms of {@code input} into token arrays. */
    private int[][] tokens(JsonNode input, String prompt, EmbeddingModel model) {
        List<JsonNode> items = new ArrayList<>();
        if (input.isString() || (input.isArray() && !input.isEmpty() && input.get(0).isNumber())) {
            items.add(input);
        } else if (input.isArray()) {
            input.forEach(items::add);
        } else {
            throw new BadRequestException("input must be a string or an array");
        }
        if (items.isEmpty() || items.size() > MAX_INPUTS) {
            throw new BadRequestException("input must have 1 to " + MAX_INPUTS + " items");
        }

        boolean texts = items.getFirst().isString();
        if (!texts && !prompt.isEmpty()) {
            throw new BadRequestException("prompt_name cannot be used with token ids");
        }
        int limit = service.maxInputTokens();
        int[][] tokens = new int[items.size()][];
        long total = 0;
        for (int i = 0; i < tokens.length; i++) {
            JsonNode item = items.get(i);
            if (texts) {
                if (!item.isString() || item.asString().isEmpty()) {
                    throw new BadRequestException("input[" + i + "] must be a non-empty string");
                }
                String value = item.asString();
                if (value.length() > model.maxInputCharacters()) {
                    throw tooLong(i, limit);
                }
                tokens[i] = model.tokenize(prompt + value);
            } else {
                tokens[i] = ids(item, i, model.vocabularySize(), limit);
            }
            if (tokens[i].length > limit) {
                throw tooLong(i, limit);
            }
            total += tokens[i].length;
            if (total > MAX_REQUEST_TOKENS) {
                throw new BadRequestException("The inputs have more than " + MAX_REQUEST_TOKENS + " tokens");
            }
        }
        return tokens;
    }

    private static int[] ids(JsonNode item, int i, int vocabulary, int limit) {
        if (!item.isArray() || item.isEmpty()) {
            throw new BadRequestException("input[" + i + "] must be a non-empty array of token ids");
        }
        if (item.size() > limit) {
            throw tooLong(i, limit);
        }
        int[] ids = new int[item.size()];
        for (int j = 0; j < ids.length; j++) {
            JsonNode id = item.get(j);
            if (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue() < 0 || id.intValue() >= vocabulary) {
                throw new BadRequestException("input[" + i + "] has an invalid token id");
            }
            ids[j] = id.intValue();
        }
        return ids;
    }

    private static BadRequestException tooLong(int i, int limit) {
        return new BadRequestException("input[" + i + "] has more than " + limit + " tokens");
    }

    private static String base64(float[] vector) {
        ByteBuffer bytes = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        bytes.asFloatBuffer().put(vector);
        return Base64.getEncoder().encodeToString(bytes.array());
    }
}
