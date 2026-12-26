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
package smile.serve.rerank;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.NotFoundException;
import smile.rerank.RerankModel;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** What the two rerank APIs share: reading fields, checking them and ordering the results. */
final class Reranking {
    /** The most documents of a request. */
    static final int MAX_DOCUMENTS = 1000;
    /** Fields of other servers and clients that have no effect here. */
    static final Set<String> IGNORED = Set.of("priority", "cache_salt", "request_id", "user");

    private Reranking() {
    }

    static Map<?, ?> parse(ObjectMapper mapper, String body) {
        try {
            if (mapper.readValue(body == null ? "" : body, Object.class) instanceof Map<?, ?> map) {
                return map;
            }
        } catch (JacksonException e) {
            // The same answer as for JSON that is not an object.
        }
        throw new BadRequestException("The request body must be a JSON object");
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new BadRequestException(message);
        }
    }

    static void checkModel(RerankService service, Object model) {
        if (!service.modelName().equals(model)) {
            throw new NotFoundException("The model '" + model + "' does not exist");
        }
    }

    static String text(Object value, String name) {
        require(value instanceof String s && !s.isBlank(), name + " must be a non-empty string");
        return (String) value;
    }

    static int positive(Object value, String name) {
        require((value instanceof Integer || value instanceof Long) && ((Number) value).longValue() >= 1,
                name + " must be a positive integer");
        return (int) Math.min(((Number) value).longValue(), Integer.MAX_VALUE);
    }

    /** The texts of the documents; with {@code objects}, {@code {"text": ...}} is accepted too. */
    static List<String> documents(Object value, boolean objects) {
        require(value instanceof List<?> list && !list.isEmpty(), "documents is required: a non-empty array");
        List<?> list = (List<?>) value;
        require(list.size() <= MAX_DOCUMENTS, "At most " + MAX_DOCUMENTS + " documents are supported");
        List<String> documents = new ArrayList<>(list.size());
        for (Object document : list) {
            if (objects && document instanceof Map<?, ?> map && map.size() == 1) {
                document = map.get("text");
            }
            require(document instanceof String, objects
                    ? "A document must be a string or {\"text\": string}" : "A document must be a string");
            documents.add((String) document);
        }
        return documents;
    }

    static RerankModel.Ranking rank(RerankService service, String query, List<String> documents,
                                    RerankModel.Options options) {
        try {
            return service.rank(query, documents, options);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
    }

    /** The results from the highest score down, at most {@code topN}. */
    static List<Map<String, Object>> results(double[] scores, int topN) {
        return IntStream.range(0, scores.length).boxed()
                .sorted(Comparator.comparingDouble((Integer i) -> scores[i]).reversed())
                .limit(topN)
                .map(i -> {
                    Map<String, Object> result = new LinkedHashMap<>();
                    result.put("index", i);
                    result.put("relevance_score", scores[i]);
                    return result;
                })
                .toList();
    }
}
