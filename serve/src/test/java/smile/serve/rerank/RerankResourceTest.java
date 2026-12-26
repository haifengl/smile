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

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import smile.rerank.RerankModel;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.*;

/** The HTTP side of reranking, with a model that answers without a neural network. */
@QuarkusTest
public class RerankResourceTest {
    @Inject
    RerankService service;

    private final List<RerankModel.Options> options = new CopyOnWriteArrayList<>();

    /** Scores a document by its length. */
    private class FakeModel implements RerankModel {
        @Override
        public String name() {
            return "fake";
        }

        @Override
        public int maxInputTokens() {
            return 100;
        }

        @Override
        public Ranking rank(String query, List<String> documents, Options how) {
            if ("long".equals(query)) throw new IllegalArgumentException("no room for a document");
            options.add(how);
            double[] scores = documents.stream().mapToDouble(d -> d.length() / 10.0).toArray();
            return new Ranking(scores, 7L * documents.size());
        }

        @Override
        public void close() {
        }
    }

    @BeforeEach
    public void setUp() {
        service.use(new FakeModel(), "fake-reranker");
    }

    private static ValidatableResponse post(String path, String body) {
        return given().contentType("application/json").body(body).when().post(path).then();
    }

    @Test
    public void testJina() {
        post("/v1/rerank", "{\"model\": \"fake-reranker\", \"query\": \"q\", \"top_n\": 2, "
                + "\"documents\": [\"a\", {\"text\": \"abc\"}, \"ab\"]}")
                .statusCode(200)
                .body("model", equalTo("fake-reranker"))
                .body("results.index", contains(1, 2))
                .body("results[0].relevance_score", equalTo(0.3f))
                .body("results[0].document.text", equalTo("abc"))
                .body("usage.total_tokens", equalTo(21));
        assertEquals(8192, options.getLast().maxDocumentTokens());
        post("/v1/rerank", "{\"query\": \"q\", \"documents\": [\"a\"], \"return_documents\": false, "
                + "\"max_doc_length\": 5, \"instruction\": \"i\", \"priority\": 1}")
                .statusCode(200).body("results[0].document", nullValue());
        assertEquals(new RerankModel.Options("i", 5), options.getLast());
    }

    @Test
    public void testCohere() {
        post("/v2/rerank", "{\"model\": \"fake-reranker\", \"query\": \"q\", \"documents\": [\"a\", \"ab\"]}")
                .statusCode(200)
                .body("id", startsWith("rerank-"))
                .body("results.index", contains(1, 0))
                .body("results[0].document", nullValue())
                .body("meta.tokens.input_tokens", equalTo(14));
        assertEquals(4096, options.getLast().maxDocumentTokens());
    }

    @Test
    public void testRefusedRequests() {
        for (String path : List.of("/v1/rerank", "/v2/rerank")) {
            post(path, "{\"model\": \"other\", \"query\": \"q\", \"documents\": [\"a\"]}").statusCode(404);
            for (String body : List.of("[]", "not json", "{\"documents\": [\"a\"]}", "{\"query\": \"q\"}",
                    "{\"query\": \"q\", \"documents\": []}", "{\"query\": \"\", \"documents\": [\"a\"]}",
                    "{\"query\": \"q\", \"documents\": [1]}", "{\"query\": \"q\", \"documents\": [\"a\"], \"top_n\": 0}",
                    "{\"query\": \"q\", \"documents\": [\"a\"], \"relevant_spans\": {}}",
                    "{\"query\": \"q\", \"documents\": [{\"image\": \"x\"}]}")) {
                post(path, body).statusCode(400).body("error.type", equalTo("invalid_request_error"));
            }
            post(path, "{\"query\": \"long\", \"documents\": [\"a\"]}")
                    .statusCode(400).body("error.message", containsString("no room"));
            post(path, "{\"query\": \"q\", \"documents\": [" + "\"a\",".repeat(1000) + "\"a\"]}").statusCode(400);
        }
        post("/v1/rerank", "{\"query\": \"q\", \"documents\": [\"a\"], \"max_doc_length\": 8193}").statusCode(400);
        post("/v1/rerank", "{\"query\": \"q\", \"documents\": [\"a\"], \"return_embeddings\": true}").statusCode(400);
        post("/v2/rerank", "{\"query\": \"q\", \"documents\": [{\"text\": \"a\"}]}").statusCode(400);
        post("/v2/rerank", "{\"query\": \"q\", \"documents\": [\"a\"], \"return_documents\": true}").statusCode(400);
        assertTrue(options.isEmpty());
    }

    @Test
    public void testModelIsListed() {
        given().when().get("/v1/models").then().statusCode(200).body("data.id", hasItem("fake-reranker"));
    }
}
