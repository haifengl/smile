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
package smile.chat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import smile.chat.agent.ChatAgentBridge;
import smile.chat.agent.NoOpChatAgentBridge;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for graceful chat-service failover when no LLM is configured.
 *
 * <p>When no {@code smile.chat.model} is configured, {@link ChatService} starts
 * in an unavailable state without contacting Hugging Face Hub or failing startup.
 *
 * @author Haifeng Li
 */
@QuarkusTest
public class ChatServiceTest {

    @Inject
    ChatService chatService;

    @Inject
    ChatServiceConfig chatServiceConfig;

    @Inject
    ChatAgentBridge agentBridge;

    @Test
    public void testGivenPluginClasspathWhenStartedThenArcWiresExpectedChatAgentBridge() {
        // Given Quarkus ArC discovery with or without the kirin plugin on the classpath
        boolean kirinPresent;
        try {
            Class.forName("ioa.kirin.KirinAgentBridge");
            kirinPresent = true;
        } catch (ClassNotFoundException e) {
            kirinPresent = false;
        }

        // When ChatAgentBridge is injected
        // Then ArC overrides @DefaultBean NoOpChatAgentBridge whenever kirin is staged
        if (kirinPresent) {
            assertTrue(agentBridge.isAvailable(), "KirinAgentBridge should override NoOpChatAgentBridge");
            assertFalse(agentBridge instanceof NoOpChatAgentBridge,
                    "Expected KirinAgentBridge CDI bean, got NoOpChatAgentBridge");
        } else {
            assertFalse(agentBridge.isAvailable(), "NoOpChatAgentBridge should report unavailable without kirin plugin");
        }
    }

    @Test
    public void testGivenNoConfiguredModelWhenStartedThenChatServiceIsUnavailable() {
        // Given no smile.chat.model configured
        // When the application starts
        // Then chat stays unavailable (no HF download attempted)
        assertFalse(chatService.isAvailable());
        assertEquals("unknown", chatService.modelName());
        assertTrue(chatService.listOpenAiModels().isEmpty());
    }

    @Test
    public void testGivenUnavailableModelWhenChatRequestedThenReturns503() {
        // Given the chat model is not loaded
        var body = """
                {"messages":[{"role":"user","content":"hi"}],"max_tokens":8}
                """;
        // When posting a chat completion with stream:true
        // Then the response is HTTP 503
        given()
            .contentType(ContentType.JSON)
            .body(body)
            .when().post("/v1/chat/completions")
            .then()
                .statusCode(503);
    }

    @Test
    public void testGivenUnavailableModelWhenNonStreamingThenReturns503() {
        var body = """
                {"stream":false,"messages":[{"role":"user","content":"hi"}],"max_completion_tokens":8}
                """;
        given()
            .contentType(ContentType.JSON)
            .accept(ContentType.JSON)
            .body(body)
            .when().post("/v1/chat/completions")
            .then()
                .statusCode(503);
    }

    @Test
    public void testGivenStreamFlagInBodyWhenParsedThenHonorsFalse() {
        assertFalse(ChatCompletionsStreamFlag.streamFlag("{}".getBytes()));
        assertTrue(ChatCompletionsStreamFlag.streamFlag("{\"stream\":true}".getBytes()));
        assertFalse(ChatCompletionsStreamFlag.streamFlag("{\"stream\":false}".getBytes()));
        assertFalse(ChatCompletionsStreamFlag.streamFlag("{\"stream\": false, \"messages\":[]}".getBytes()));
        assertTrue(ChatCompletionsStreamFlag.streamFlag("{\"stream\":\"true\"}".getBytes()));
        assertFalse(ChatCompletionsStreamFlag.streamFlag("{\"stream\":\"false\"}".getBytes()));
    }

    @Test
    public void testGivenHuggingFaceRepoIdWhenCheckedThenAccepted() {
        assertTrue(ChatService.looksLikeHuggingFaceRepoId("meta-llama/Llama-3.1-8B"));
        assertTrue(ChatService.looksLikeHuggingFaceRepoId("org/model-name"));
    }

    @Test
    public void testGivenFilesystemPathWhenCheckedThenRejectedAsHuggingFaceId() {
        assertFalse(ChatService.looksLikeHuggingFaceRepoId("serve/src/test/resources/no-such-model"));
        assertFalse(ChatService.looksLikeHuggingFaceRepoId("../model/Llama3.1-8B-Instruct"));
        assertFalse(ChatService.looksLikeHuggingFaceRepoId("/abs/path/model"));
        assertFalse(ChatService.looksLikeHuggingFaceRepoId("C:\\models\\llama"));
        assertFalse(ChatService.looksLikeHuggingFaceRepoId("just-a-name"));
        assertFalse(ChatService.looksLikeHuggingFaceRepoId(""));
        assertFalse(ChatService.looksLikeHuggingFaceRepoId(null));
    }

    @Test
    public void testGivenModelIdWhenMatchedThenEmptyOrExactAccepted() {
        String loaded = "meta-llama/Llama-3.1-8B-Instruct";
        assertTrue(ChatService.matchesModelId(null, loaded));
        assertTrue(ChatService.matchesModelId("", loaded));
        assertTrue(ChatService.matchesModelId("   ", loaded));
        assertTrue(ChatService.matchesModelId(loaded, loaded));
        assertTrue(ChatService.matchesModelId("  " + loaded + "  ", loaded));
        assertFalse(ChatService.matchesModelId("meta/llama3", loaded));
        assertFalse(ChatService.matchesModelId("other-model", loaded));
    }

    @Test
    public void testGivenModelSpecWhenPublicIdDerivedThenUsesRepoOrDirectoryName() throws Exception {
        assertEquals("meta-llama/Llama-3.1-8B-Instruct",
                ChatService.publicModelId("meta-llama/Llama-3.1-8B-Instruct"));
        assertEquals("Qwen/Qwen2.5-7B-Instruct",
                ChatService.publicModelId("Qwen/Qwen2.5-7B-Instruct"));
        assertEquals("unknown", ChatService.publicModelId(null));
        assertEquals("unknown", ChatService.publicModelId("  "));
        Path dir = Files.createTempDirectory("smile-chat-model-id");
        try {
            assertEquals(dir.getFileName().toString(), ChatService.publicModelId(dir.toString()));
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void testGivenLocalCheckpointWhenTokenizerResolvedThenPrefersOriginalThenRoot() throws Exception {
        Path dir = Files.createTempDirectory("smile-chat-tok");
        try {
            Path original = dir.resolve("original");
            Files.createDirectories(original);
            Path tok = original.resolve("tokenizer.model");
            Files.writeString(tok, "dummy");
            String resolved = ChatService.resolveLocalTokenizer(dir);
            assertTrue(resolved.endsWith("original/tokenizer.model")
                    || resolved.endsWith("original\\tokenizer.model"));

            Files.delete(tok);
            Files.delete(original);
            Path rootTok = dir.resolve("tokenizer.model");
            Files.writeString(rootTok, "dummy");
            resolved = ChatService.resolveLocalTokenizer(dir);
            assertTrue(resolved.endsWith("tokenizer.model"));

            Files.delete(rootTok);
            Path jsonTok = dir.resolve("tokenizer.json");
            Files.writeString(jsonTok, "{}");
            resolved = ChatService.resolveLocalTokenizer(dir);
            assertTrue(resolved.endsWith("tokenizer.json"));
        } finally {
            // best-effort cleanup
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @Test
    public void testGivenBrokenOriginalTokenizerSymlinkWhenResolvedThenFallsBackToRoot() throws Exception {
        Path dir = Files.createTempDirectory("smile-chat-tok-broken");
        try {
            Path original = dir.resolve("original");
            Files.createDirectories(original);
            // Same wrong relative target HF caches sometimes contain for nested files.
            Files.createSymbolicLink(original.resolve("tokenizer.model"),
                    Path.of("../../blobs/missing"));
            Path rootTok = dir.resolve("tokenizer.model");
            Files.writeString(rootTok, "dummy");

            String resolved = ChatService.resolveLocalTokenizer(dir);
            assertTrue(resolved.endsWith("tokenizer.model"));
            assertFalse(resolved.contains("original"));
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                    }
                });
            }
        }
    }

    @Test
    public void testGivenSamplingOverridesThenOverlayCarriesThem() {
        ChatServiceConfig set = DynamicChatConfig.overlay(chatServiceConfig, "m",
                new JsonObject().put("temperature", 0.4).put("top_p", 0.7));
        assertEquals(Optional.of(0.4), set.temperature());
        assertEquals(Optional.of(0.7), set.topP());

        ChatServiceConfig camel = DynamicChatConfig.overlay(chatServiceConfig, "m",
                new JsonObject().put("topP", "0.6"));
        assertEquals(Optional.of(0.6), camel.topP());

        ChatServiceConfig cleared = DynamicChatConfig.overlay(chatServiceConfig, "m",
                new JsonObject().put("temperature", (Object) null));
        assertTrue(cleared.temperature().isEmpty());

        ChatServiceConfig untouched = DynamicChatConfig.overlay(chatServiceConfig, "m", null);
        assertEquals(chatServiceConfig.temperature(), untouched.temperature());
        assertEquals(chatServiceConfig.topP(), untouched.topP());
    }

    @Test
    public void testGivenServedModelNameOverrideWhenResolvedThenOverridesLocalPath() throws Exception {
        Path dir = Files.createTempDirectory("current-deepseek-primary");
        try {
            ChatServiceConfig withSnake = DynamicChatConfig.overlay(
                    chatServiceConfig, dir.toString(),
                    new JsonObject().put("served_model_name", "deepseek-ai/DeepSeek-V4.1-Flash-1017"));
            assertEquals("deepseek-ai/DeepSeek-V4.1-Flash-1017",
                    ChatService.resolveServedModelName(dir.toString(), withSnake));

            ChatServiceConfig withCamel = DynamicChatConfig.overlay(
                    chatServiceConfig, dir.toString(),
                    new JsonObject().put("servedModelName", "  Qwen/Qwen3.8-27B  "));
            assertEquals("Qwen/Qwen3.8-27B",
                    ChatService.resolveServedModelName(dir.toString(), withCamel));

            ChatServiceConfig blankOverride = DynamicChatConfig.overlay(
                    chatServiceConfig, dir.toString(),
                    new JsonObject().put("served_model_name", "   "));
            assertEquals(dir.getFileName().toString(),
                    ChatService.resolveServedModelName(dir.toString(), blankOverride));

            ChatServiceConfig withoutOverride = DynamicChatConfig.overlay(
                    chatServiceConfig, dir.toString(), null);
            assertEquals(dir.getFileName().toString(),
                    ChatService.resolveServedModelName(dir.toString(), withoutOverride));
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    @Test
    public void testGivenAuxDeviceOverridesWhenResolvedThroughChatServiceThenAppliesExplicitAndAutoBalance() {
        // Given — 2-GPU TP group with no overrides: auto-balances DSpark on rank 1, vision on rank 0 (both off rank 0
        // when the group has more GPUs)
        byte[] tp2 = {0, 1};
        ChatServiceConfig defaultCfg = DynamicChatConfig.overlay(chatServiceConfig, "test-model", null);
        var auto = ChatService.auxDevicePlacement(defaultCfg, tp2);
        assertEquals(1, auto.dspark().device().index());
        assertEquals(0, auto.vision().device().index());
        assertFalse(auto.vision().explicit());
        assertFalse(auto.dspark().explicit());

        // When — explicit JSON overrides pin vision to external GPU 2 and DSpark to TP rank 1
        ChatServiceConfig customCfg = DynamicChatConfig.overlay(
                chatServiceConfig, "test-model",
                new JsonObject().put("vision_device", 2).put("dspark_device", 1));
        var custom = ChatService.auxDevicePlacement(customCfg, tp2);

        // Then
        assertEquals(2, custom.vision().device().index());
        assertTrue(custom.vision().isExternal());
        assertTrue(custom.vision().explicit());
        assertEquals(1, custom.dspark().device().index());
        assertEquals(1, custom.dspark().tpRank());
        assertTrue(custom.dspark().explicit());

        // And — camelCase alias works too
        ChatServiceConfig camelCfg = DynamicChatConfig.overlay(
                chatServiceConfig, "test-model",
                new JsonObject().put("visionDevice", 0).put("dsparkDevice", 3));
        var camel = ChatService.auxDevicePlacement(camelCfg, tp2);
        assertEquals(0, camel.vision().device().index());
        assertEquals(0, camel.vision().tpRank());
        assertEquals(3, camel.dspark().device().index());
        assertTrue(camel.dspark().isExternal());
    }

    @Test
    public void testGivenSpeculativeTurnedOffWhenPlacementResolvedThenTheDraftIsNotLoaded() {
        byte[] tp4 = {0, 1, 2, 3};
        ChatServiceConfig on = DynamicChatConfig.overlay(
                chatServiceConfig, "test-model", new JsonObject().put("speculative", true));
        assertTrue(ChatService.auxDevicePlacement(on, tp4).loadDraft());

        ChatServiceConfig off = DynamicChatConfig.overlay(
                chatServiceConfig, "test-model", new JsonObject().put("speculative", false));
        var placement = ChatService.auxDevicePlacement(off, tp4);
        assertFalse(placement.loadDraft());
        // placement of the other components is unaffected
        assertEquals(1, placement.dspark().tpRank());
        assertEquals(2, placement.vision().tpRank());
    }
}
