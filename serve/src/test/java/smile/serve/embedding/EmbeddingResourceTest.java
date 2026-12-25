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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import smile.embedding.EmbeddingModel;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.*;

/** The HTTP side of embeddings, with a model that answers without a neural network. */
@QuarkusTest
public class EmbeddingResourceTest {
    private static final String URL = "/v1/embeddings";

    @Inject
    EmbeddingService service;

    /** The token inputs of each call of the model. */
    private final List<int[][]> calls = new CopyOnWriteArrayList<>();
    /** Each call takes a permit, which holds the model busy until there is one. */
    private volatile Semaphore gate;

    /** Tokens are the characters between 1 (begin) and 2 (end); a vector is (length, first id, 0, 0). */
    private class FakeModel implements EmbeddingModel {
        @Override
        public String name() {
            return "fake";
        }

        @Override
        public int dimensions() {
            return 4;
        }

        @Override
        public int[] supportedDimensions() {
            return new int[] {2, 4};
        }

        @Override
        public int maxInputTokens() {
            return 20000;
        }

        @Override
        public int maxInputCharacters() {
            return 100000;
        }

        @Override
        public int vocabularySize() {
            return 128;
        }

        @Override
        public Map<String, String> prompts() {
            return Map.of("query", "q: ");
        }

        @Override
        public int[] tokenize(String text) {
            return IntStream.concat(IntStream.concat(IntStream.of(1), text.chars().map(c -> c % 128)),
                    IntStream.of(2)).toArray();
        }

        @Override
        public float[][] embed(int[][] tokens) {
            calls.add(tokens);
            Semaphore permits = gate;
            if (permits != null) {
                try {
                    assertTrue(permits.tryAcquire(30, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            float[][] vectors = new float[tokens.length][];
            for (int i = 0; i < tokens.length; i++) {
                if (tokens[i][0] == 99) throw new IllegalStateException("boom");
                double length = Math.hypot(tokens[i].length, tokens[i][0]);
                vectors[i] = new float[] {(float) (tokens[i].length / length), (float) (tokens[i][0] / length), 0, 0};
            }
            return vectors;
        }

        @Override
        public void close() { }
    }

    @BeforeEach
    void setUp() {
        service.use(new FakeModel(), "gemma");
    }

    @AfterEach
    void tearDown() {
        gate = null;
        service.use(null, "unknown"); // other tests list the loaded models
    }

    private static ValidatableResponse post(String body) {
        return given().contentType("application/json").body(body).post(URL).then();
    }

    private static String request(String rest) {
        return "{\"model\":\"gemma\"," + rest + "}";
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "timed out");
            Thread.sleep(10);
        }
    }

    @Test
    public void testFourFormsOfInput() {
        post(request("\"input\":\"hi\"")).statusCode(200)
                .body("object", equalTo("list"))
                .body("model", equalTo("gemma"))
                .body("data", hasSize(1))
                .body("data[0].object", equalTo("embedding"))
                .body("data[0].embedding", hasSize(4))
                .body("usage.prompt_tokens", equalTo(4))
                .body("usage.total_tokens", equalTo(4));
        post(request("\"input\":[\"hi\",\"there\"],\"user\":\"u\"")).statusCode(200)
                .body("data", hasSize(2))
                .body("data[1].index", equalTo(1))
                .body("usage.prompt_tokens", equalTo(11));
        post(request("\"input\":[5,6,7]")).statusCode(200)
                .body("data", hasSize(1))
                .body("usage.prompt_tokens", equalTo(3));
        post(request("\"input\":[[5,6],[7]]")).statusCode(200)
                .body("data", hasSize(2))
                .body("usage.prompt_tokens", equalTo(3));
    }

    @Test
    public void testDimensionsBase64AndPrompt() {
        float x = post(request("\"input\":\"hi\"")).statusCode(200).extract().jsonPath().getFloat("data[0].embedding[0]");
        List<Float> cut = post(request("\"input\":\"hi\",\"dimensions\":2")).statusCode(200)
                .extract().jsonPath().getList("data[0].embedding", Float.class);
        assertEquals(2, cut.size());
        assertEquals(x, cut.getFirst(), 1e-6);

        String encoded = post(request("\"input\":\"hi\",\"encoding_format\":\"base64\"")).statusCode(200)
                .extract().path("data[0].embedding");
        var floats = ByteBuffer.wrap(Base64.getDecoder().decode(encoded)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        assertEquals(4, floats.remaining());
        assertEquals(x, floats.get(0), 1e-6);

        post(request("\"input\":\"hi\",\"prompt_name\":\"query\"")).statusCode(200)
                .body("usage.prompt_tokens", equalTo(7));
    }

    @Test
    public void testBadRequests() {
        for (String body : List.of("", "[1]", "{", "{\"input\":\"hi\"}", request("\"x\":1"),
                request("\"input\":\"\""), request("\"input\":[]"), request("\"input\":[\"a\",\"\"]"),
                request("\"input\":[\"a\",1]"), request("\"input\":[[]]"), request("\"input\":[1,-1]"),
                request("\"input\":[1,128]"), request("\"input\":[1.5]"), request("\"input\":{}"),
                request("\"input\":\"a\",\"dimensions\":3"), request("\"input\":\"a\",\"dimensions\":\"2\""),
                request("\"input\":\"a\",\"encoding_format\":\"int8\""),
                request("\"input\":\"a\",\"prompt_name\":\"nope\""),
                request("\"input\":[1],\"prompt_name\":\"query\""))) {
            post(body).statusCode(400).body("error.type", equalTo("invalid_request_error"));
        }
        post("{\"model\":\"other\",\"input\":\"a\"}").statusCode(404).body("error.message", containsString("other"));
        assertTrue(calls.isEmpty());
    }

    @Test
    public void testTooLongInputs() {
        // 8192 is the default limit of the service, below the model's.
        post(request("\"input\":[\"a\",\"" + "a".repeat(8191) + "\"]")).statusCode(400)
                .body("error.message", containsString("input[1] has more than 8192 tokens"));
        post(request("\"input\":\"" + "a".repeat(100001) + "\"")).statusCode(400);
        post(request("\"input\":\"" + "a".repeat(8190) + "\"")).statusCode(200);
        // More than 300,000 tokens in all.
        String item = "\"" + "a".repeat(8000) + "\"";
        post(request("\"input\":[" + String.join(",", java.util.Collections.nCopies(38, item)) + "]"))
                .statusCode(400).body("error.message", containsString("300000"));
        post(request("\"input\":[" + String.join(",", java.util.Collections.nCopies(2049, "\"a\"")) + "]"))
                .statusCode(400);
    }

    @Test
    public void testShortRequestDoesNotWaitForAllOfALongOne() throws Exception {
        gate = new Semaphore(0);
        // Six inputs of 8000 tokens: two fit in a round of 16384.
        int[][] inputs = new int[6][8000];
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try (executor) {
            var big = CompletableFuture.supplyAsync(() -> service.embed(inputs), executor);
            await(() -> calls.size() == 1);
            var small = CompletableFuture.supplyAsync(() -> service.embed(new int[][] {{3}}), executor);
            Thread.sleep(200); // until the small request is queued
            gate.release(2);
            assertEquals(1, small.get(30, TimeUnit.SECONDS).length);
            assertFalse(big.isDone());
            gate.release(10);
            float[][] vectors = big.get(30, TimeUnit.SECONDS);
            assertEquals(6, vectors.length);
            for (float[] vector : vectors) {
                assertNotNull(vector);
            }
        }
        assertEquals(2, calls.getFirst().length);
    }

    @Test
    public void testFailuresAndTooManyRequests() throws Exception {
        post(request("\"input\":[99]")).statusCode(500);
        post(request("\"input\":\"still works\"")).statusCode(200);

        gate = new Semaphore(0);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try (executor) {
            // The default of smile.embedding.max-pending is 64.
            var pending = IntStream.range(0, 64)
                    .mapToObj(i -> CompletableFuture.supplyAsync(() -> service.embed(new int[][] {{3}}), executor))
                    .toList();
            await(() -> {
                try {
                    post(request("\"input\":\"a\"")).statusCode(429).body("error.code", equalTo(429));
                    return true;
                } catch (AssertionError e) {
                    gate.release();
                    return false;
                }
            });
            gate.release(1000);
            for (var future : pending) {
                assertEquals(1, future.get(30, TimeUnit.SECONDS).length);
            }
        }
    }

    @Test
    public void testModelIsListed() {
        given().get("/v1/models").then().statusCode(200).body("data.id", hasItem("gemma"))
                .body("data.kind", hasItem("EMBEDDING"));
    }

    @Test
    public void testWithoutModel() {
        service.use(null, "unknown");
        post(request("\"input\":\"a\"")).statusCode(503);
    }
}
