/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat.proxy;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import com.sun.net.httpserver.HttpServer;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.Test;
import smile.chat.agent.ChatAgentBridge;
import smile.chat.agent.NoOpChatAgentBridge;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests for {@code smile-chat} proxying {@code /v1/models},
 * {@code /v1/smile/*}, {@code /v1/onnx/*}, and {@code /v1/chat/completions} (streaming
 * and non-streaming, including internal media -> inline base64 data URI resolution and
 * conversation persistence) against a mock stateless upstream inference engine.
 */
@QuarkusTest
@TestProfile(ChatProxyIntegrationTest.UpstreamProfile.class)
public class ChatProxyIntegrationTest {

    static final AtomicReference<String> LAST_CHAT_BODY = new AtomicReference<>();
    static final AtomicReference<String> LAST_SESSION_ID = new AtomicReference<>();

    @Inject
    ChatAgentBridge agentBridge;

    @Inject
    UpstreamInferenceClient upstreamClient;

    public static class UpstreamProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("smile.chat.upstream.url", MockUpstreamHolder.ensureStarted());
        }
    }

    static final class MockUpstreamHolder {
        private static HttpServer server;
        private static String baseUrl;

        static synchronized String ensureStarted() {
            if (baseUrl != null) {
                return baseUrl;
            }
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/v1/models", exchange -> {
                    byte[] resp = """
                            {"object":"list","data":[
                              {"id":"demo-llm","object":"model","kind":"LLM"},
                              {"id":"iris-1","object":"model","kind":"SMILE"},
                              {"id":"resnet-1","object":"model","kind":"ONNX"}
                            ]}
                            """.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(resp);
                    }
                });
                server.createContext("/v1/smile/", exchange -> {
                    String method = exchange.getRequestMethod();
                    byte[] resp = ("{\"method\":\"" + method + "\",\"prediction\":\"setosa\"}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.getResponseHeaders().add("X-Model-Id", "iris-1");
                    exchange.getResponseHeaders().add("X-Model-Version", "2");
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(resp);
                    }
                });
                server.createContext("/v1/onnx/", exchange -> {
                    byte[] resp = "{\"outputs\":{\"logits\":[0.1,0.9]}}"
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, resp.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(resp);
                    }
                });
                AtomicReference<String> lastBody = new AtomicReference<>("");
                AtomicReference<String> lastSession = new AtomicReference<>("");
                server.createContext("/_last", exchange -> {
                    String json = "{\"session\":\"" + lastSession.get() + "\",\"body\":"
                            + (lastBody.get().isEmpty() ? "null" : lastBody.get()) + "}";
                    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(bytes);
                    }
                });
                server.createContext("/v1/chat/completions", exchange -> {
                    String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                    lastBody.set(reqBody);
                    String sid = exchange.getRequestHeaders().getFirst("x-session-id");
                    lastSession.set(sid != null ? sid : "");
                    boolean stream = reqBody.contains("\"stream\":true");
                    boolean thinkTest = reqBody.contains("think-test");
                    if (stream) {
                        String sse = thinkTest
                                ? "data: {\"id\":\"chatcmpl-think\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"reasoning_content\":\"plan \"},\"finish_reason\":null}]}\n\n"
                                        + "data: {\"id\":\"chatcmpl-think\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"step\"},\"finish_reason\":null}]}\n\n"
                                        + "data: {\"id\":\"chatcmpl-think\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Answer!\"},\"finish_reason\":null}]}\n\n"
                                        + "data: {\"id\":\"chatcmpl-think\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                        + "data: [DONE]\n\n"
                                : "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hello \"},\"finish_reason\":null}]}\n\n"
                                        + "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"world!\"},\"finish_reason\":null}]}\n\n"
                                        + "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                                        + "\"model\":\"demo-llm\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                        + "data: [DONE]\n\n";
                        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, bytes.length);
                        try (OutputStream os = exchange.getResponseBody()) {
                            os.write(bytes);
                        }
                    } else {
                        byte[] resp = """
                                {"id":"chatcmpl-sync","object":"chat.completion","created":1,"model":"demo-llm",
                                 "choices":[{"index":0,"message":{"role":"assistant","content":"Sync reply"},"finish_reason":"stop"}],
                                 "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
                                """.getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().add("Content-Type", "application/json");
                        exchange.sendResponseHeaders(200, resp.length);
                        try (OutputStream os = exchange.getResponseBody()) {
                            os.write(resp);
                        }
                    }
                });
                server.start();
                Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(0)));
                baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
                return baseUrl;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    @Test
    public void testPortalShellReturns404InStandaloneMode() {
        given()
            .when().get("/api/v1/portal/shell")
            .then()
                .statusCode(404);
    }

    @Test
    public void testChatAgentBridgeWiredCleanly() {
        assertNotNull(agentBridge);
        boolean kirinPresent;
        try {
            Class.forName("ioa.kirin.KirinAgentBridge");
            kirinPresent = true;
        } catch (ClassNotFoundException e) {
            kirinPresent = false;
        }
        if (kirinPresent) {
            assertTrue(agentBridge.isAvailable());
            assertFalse(agentBridge instanceof NoOpChatAgentBridge);
        } else {
            assertFalse(agentBridge.isAvailable());
        }
    }

    @Test
    public void testProxyModelsSmileAndOnnx() {
        given()
            .when().get("/v1/models")
            .then()
                .statusCode(200)
                .body("data.size()", equalTo(3))
                .body("data[0].id", equalTo("demo-llm"));

        given()
            .contentType(ContentType.JSON)
            .body("{\"x\":1}")
            .when().post("/v1/smile/iris-1")
            .then()
                .statusCode(200)
                .header("X-Model-Id", equalTo("iris-1"))
                .header("X-Model-Version", equalTo("2"))
                .body("prediction", equalTo("setosa"));

        given()
            .contentType(ContentType.JSON)
            .body("{\"input\":[1,2]}")
            .when().post("/v1/onnx/resnet-1")
            .then()
                .statusCode(200)
                .body("outputs.logits[1]", equalTo(0.9f));
    }

    @Test
    public void testStreamingChatResolvesInternalMediaToBase64AndPersistsConversation() throws Exception {
        // 1. Create a conversation
        String convId = given()
            .contentType(ContentType.JSON)
            .body("{}")
            .when().post("/api/v1/conversations")
            .then()
                .statusCode(200)
                .extract().path("id");

        // 2. Upload a real PNG image attachment to the conversation
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, Color.BLUE.getRGB());
        ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
        ImageIO.write(img, "png", pngOut);

        String mediaUrl = given()
            .multiPart("file", "dot.png", pngOut.toByteArray(), "image/png")
            .when().post("/api/v1/conversations/" + convId + "/content")
            .then()
                .statusCode(200)
                .extract().path("url");
        assertTrue(mediaUrl.startsWith("/api/v1/media/"));

        // 3. Stream a chat completion referencing /api/v1/media/{id}
        String req = """
                {
                  "model": "demo-llm",
                  "conversation": "%s",
                  "stream": true,
                  "messages": [
                    {
                      "role": "user",
                      "content": [
                        {"type": "text", "text": "What is in this image?"},
                        {"type": "image_url", "image_url": {"url": "%s"}}
                      ]
                    }
                  ]
                }
                """.formatted(convId, mediaUrl);

        String sseBody = given()
            .contentType(ContentType.JSON)
            .body(req)
            .when().post("/v1/chat/completions")
            .then()
                .statusCode(200)
                .extract().asString();

        assertTrue(sseBody.contains("Hello "), "SSE should forward chunks: " + sseBody);
        assertTrue(sseBody.contains("world!"), "SSE should forward chunks: " + sseBody);
        assertTrue(sseBody.contains("[DONE]"), "SSE should terminate with [DONE]: " + sseBody);

        // Verify upstream received inline data:image/png;base64,... and x-session-id (no internal media URL or conversation field)
        String sentToUpstream = java.net.http.HttpClient.newHttpClient()
                .send(java.net.http.HttpRequest.newBuilder(upstreamClient.resolve("/_last")).GET().build(),
                        java.net.http.HttpResponse.BodyHandlers.ofString())
                .body();
        assertNotNull(sentToUpstream);
        assertTrue(sentToUpstream.contains("data:image/png;base64,"),
                "Upstream must receive resolved inline data URL: " + sentToUpstream);
        assertFalse(sentToUpstream.contains("/api/v1/media/"),
                "Upstream must not see internal media URL: " + sentToUpstream);
        assertFalse(sentToUpstream.contains("\"conversation\""),
                "Upstream must not receive internal conversation field: " + sentToUpstream);
        assertTrue(sentToUpstream.contains("\"session\":\"" + convId + "\""),
                "Upstream must receive x-session-id: " + sentToUpstream);

        // 4. Verify conversation persisted both turns + model_id
        given()
            .when().get("/api/v1/conversations/" + convId)
            .then()
                .statusCode(200)
                .body("model_id", equalTo("demo-llm"));

        given()
            .when().get("/api/v1/conversations/" + convId + "/items")
            .then()
                .statusCode(200)
                .body("size()", equalTo(2))
                .body("[1].role", equalTo("assistant"))
                .body("[1].content", equalTo("Hello world!"));
    }

    @Test
    public void testNonStreamingChatPersistsConversation() {
        String convId = given()
            .contentType(ContentType.JSON)
            .body("{}")
            .when().post("/api/v1/conversations")
            .then()
                .statusCode(200)
                .extract().path("id");

        String req = """
                {
                  "model": "demo-llm",
                  "conversation": "%s",
                  "stream": false,
                  "messages": [{"role": "user", "content": "ping"}]
                }
                """.formatted(convId);

        given()
            .contentType(ContentType.JSON)
            .body(req)
            .when().post("/v1/chat/completions")
            .then()
                .statusCode(200)
                .body("choices[0].message.content", equalTo("Sync reply"));

        given()
            .when().get("/api/v1/conversations/" + convId + "/items")
            .then()
                .statusCode(200)
                .body("size()", equalTo(2))
                .body("[0].content", equalTo("ping"))
                .body("[1].content", equalTo("Sync reply"));
    }

    @Test
    public void testStreamingChatPersistsReasoningContentBeforeDone() {
        String convId = given()
            .contentType(ContentType.JSON)
            .body("{}")
            .when().post("/api/v1/conversations")
            .then()
                .statusCode(200)
                .extract().path("id");

        String req = """
                {
                  "model": "demo-llm",
                  "conversation": "%s",
                  "stream": true,
                  "messages": [{"role": "user", "content": "think-test"}]
                }
                """.formatted(convId);

        String sseBody = given()
            .contentType(ContentType.JSON)
            .body(req)
            .when().post("/v1/chat/completions")
            .then()
                .statusCode(200)
                .extract().asString();

        assertTrue(sseBody.contains("reasoning_content"), "SSE should forward reasoning_content: " + sseBody);
        assertTrue(sseBody.contains("[DONE]"), "SSE should end with [DONE]: " + sseBody);

        given()
            .when().get("/api/v1/conversations/" + convId + "/items")
            .then()
                .statusCode(200)
                .body("size()", equalTo(2))
                .body("[1].role", equalTo("assistant"))
                .body("[1].content", equalTo("<think>plan step</think>Answer!"));
    }

    @Test
    public void testChatCompletionsRejectsNullMessageElement() {
        given()
            .contentType(ContentType.JSON)
            .body("{\"model\":\"demo-llm\",\"stream\":false,\"messages\":[null]}")
            .when().post("/v1/chat/completions")
            .then()
                .statusCode(400);
    }

    @Test
    public void testInferProxyBlocksAdminRoutesAndPathTraversal() {
        // Admin POST endpoints on smile/onnx must be rejected with 403
        given()
            .contentType(ContentType.JSON)
            .body("{}")
            .when().post("/v1/smile/iris-1/unload")
            .then()
                .statusCode(403);

        given()
            .contentType(ContentType.JSON)
            .body("{}")
            .when().post("/v1/smile/iris-1/reload")
            .then()
                .statusCode(403);

        given()
            .contentType(ContentType.JSON)
            .body("{}")
            .when().post("/v1/onnx/resnet-1/unload")
            .then()
                .statusCode(403);

        // Admin PUT/DELETE/models-load endpoints are not exposed on InferProxyResource
        given()
            .contentType(ContentType.JSON)
            .body("{\"version\":\"1\"}")
            .when().put("/v1/smile/iris-1/aliases/prod")
            .then()
                .statusCode(405);

        given()
            .when().delete("/v1/smile/iris-1/aliases/prod")
            .then()
                .statusCode(405);

        given()
            .contentType(ContentType.JSON)
            .body("{\"path\":\"/tmp/m.sml\"}")
            .when().post("/v1/models/load")
            .then()
                .statusCode(405);

        // Path validation rejects traversal, encoded separators, and query injection
        assertThrows(BadRequestException.class,
                () -> InferProxyResource.resolveSafePath("/v1/smile/", "../models/load"));
        assertThrows(BadRequestException.class,
                () -> InferProxyResource.resolveSafePath("/v1/smile/", "..%2Fmodels%2Fload"));
        assertThrows(BadRequestException.class,
                () -> InferProxyResource.resolveSafePath("/v1/smile/", "iris-1?admin=1"));
        assertThrows(BadRequestException.class,
                () -> InferProxyResource.resolveSafePath("/v1/smile/", "iris-1\\..\\models"));
        assertEquals("/v1/smile/iris-1/versions/2",
                InferProxyResource.resolveSafePath("/v1/smile/", "iris-1/versions/2"));

        // Online update route rejected with 405 when allowOnlineUpdate=false
        InferProxyResource proxy = new InferProxyResource();
        proxy.upstreamConfig = new UpstreamConfig() {
            @Override public String url() { return "http://127.0.0.1:8888"; }
            @Override public java.util.Optional<String> apiKey() { return java.util.Optional.empty(); }
            @Override public int connectTimeoutSeconds() { return 5; }
            @Override public int requestTimeoutSeconds() { return 30; }
            @Override public boolean allowOnlineUpdate() { return false; }
        };
        var disabledResp = proxy.postSmile("iris-1/update", "{}".getBytes(StandardCharsets.UTF_8), null, null);
        assertEquals(405, disabledResp.getStatus());
    }

    @Test
    public void testReadinessHealthCheckProbesUpstream() {
        given()
            .when().get("/q/health/ready")
            .then()
                .statusCode(200)
                .body("status", equalTo("UP"))
                .body("checks.find { it.name == 'smile-chat-readiness' }.data.upstream_reachable", equalTo(true));
    }
}
