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
 * Jina's rerank API, {@code POST /v1/rerank}. Requests are not logged.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Path("/v1/rerank")
public class RerankResource {
    /** The most {@code max_doc_length} of the API. */
    private static final int MAX_DOC_LENGTH = 8192;

    @Inject
    RerankService service;

    @Inject
    ObjectMapper objectMapper;

    /**
     * Ranks documents against a query.
     *
     * @param body the JSON request: {@code query}, {@code documents}, and optionally {@code model},
     *             {@code top_n}, {@code return_documents}, {@code max_doc_length} and {@code instruction}.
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
        int maxDocumentTokens = MAX_DOC_LENGTH;
        boolean returnDocuments = true;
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
                case "max_doc_length" -> {
                    maxDocumentTokens = Reranking.positive(value, name);
                    Reranking.require(maxDocumentTokens <= MAX_DOC_LENGTH,
                            "max_doc_length must be at most " + MAX_DOC_LENGTH);
                }
                case "return_documents" -> {
                    Reranking.require(value instanceof Boolean, "return_documents must be a boolean");
                    returnDocuments = (Boolean) value;
                }
                case "return_embeddings" -> Reranking.require(Boolean.FALSE.equals(value),
                        "return_embeddings is not supported");
                default -> throw new BadRequestException("Unsupported field: " + name);
            }
        }
        Reranking.require(query != null, "query is required");
        List<String> texts = Reranking.documents(documents, true);
        RerankModel.Ranking ranking = Reranking.rank(service, query, texts,
                new RerankModel.Options(instruction, maxDocumentTokens));

        var results = Reranking.results(ranking.scores(), topN);
        if (returnDocuments) {
            results.forEach(r -> r.put("document", Map.of("text", texts.get((Integer) r.get("index")))));
        }
        var usage = new LinkedHashMap<String, Object>();
        usage.put("total_tokens", ranking.inputTokens());
        usage.put("prompt_tokens", ranking.inputTokens());
        var response = new LinkedHashMap<String, Object>();
        response.put("model", service.modelName());
        response.put("object", "list");
        response.put("usage", usage);
        response.put("results", results);
        return response;
    }
}
