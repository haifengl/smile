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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import io.quarkus.arc.profile.UnlessBuildProfile;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import smile.rerank.RerankModel;
import tools.jackson.databind.ObjectMapper;

/**
 * Cohere's rerank API, {@code POST /v2/rerank}. Requests are not logged.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Path("/v2/rerank")
public class CohereRerankResource {
    /** The default of {@code max_tokens_per_doc}. */
    private static final int MAX_TOKENS_PER_DOC = 4096;

    @Inject
    RerankService service;

    @Inject
    ObjectMapper objectMapper;

    /**
     * Ranks documents against a query.
     *
     * @param body the JSON request: {@code query}, {@code documents}, and optionally {@code model},
     *             {@code top_n}, {@code max_tokens_per_doc} and {@code instruction}.
     * @return the response.
     */
    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    @Blocking
    public Map<String, Object> rerank(String body) {
        service.model();
        String query = null;
        Object documents = null;
        String instruction = null;
        int topN = Integer.MAX_VALUE;
        int maxDocumentTokens = MAX_TOKENS_PER_DOC;
        for (var field : Reranking.parse(objectMapper, body).entrySet()) {
            String name = (String) field.getKey();
            Object value = field.getValue();
            if (value == null || Reranking.IGNORED.contains(name)) continue;
            switch (name) {
                case "model" -> Reranking.checkModel(service, value);
                case "query" -> query = Reranking.text(value, name);
                case "documents" -> documents = value;
                case "instruction" -> instruction = Reranking.text(value, name);
                case "top_n" -> topN = Reranking.positive(value, name);
                case "max_tokens_per_doc" -> maxDocumentTokens = Reranking.positive(value, name);
                default -> throw new BadRequestException("Unsupported field: " + name);
            }
        }
        Reranking.require(query != null, "query is required");
        List<String> texts = Reranking.documents(documents, false);
        RerankModel.Ranking ranking = Reranking.rank(service, query, texts,
                new RerankModel.Options(instruction, maxDocumentTokens));

        var meta = new LinkedHashMap<String, Object>();
        meta.put("api_version", Map.of("version", "2"));
        // A gateway counts the tokens of a request from here.
        meta.put("tokens", Map.of("input_tokens", ranking.inputTokens(), "output_tokens", 0));
        var response = new LinkedHashMap<String, Object>();
        response.put("id", "rerank-" + UUID.randomUUID().toString().replace("-", ""));
        response.put("results", Reranking.results(ranking.scores(), topN));
        response.put("meta", meta);
        return response;
    }
}
