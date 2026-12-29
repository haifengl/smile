/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.mistral;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import smile.llm.ChatOptions;
import smile.llm.ContentPart;
import smile.llm.FunctionCall;
import smile.llm.FunctionDefinition;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.ToolCall;
import smile.llm.ToolChoice;
import smile.llm.ToolDefinition;
import smile.llm.template.MistralChatEncoder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests of {@link Mistral5Tokenizer} and {@link MistralChatEncoder} against the ids of {@code mistral-common}
 * ({@code deep/tools/gen_mistral5_goldens.py}). Skipped unless the checkpoint's {@code tekken.json} is in
 * {@code MISTRAL5_DIR} (default {@code model/mistral5-flash}).
 */
public class Mistral5TokenizerTest {
    private static Mistral5Tokenizer tokenizer;
    private static JsonNode goldens;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @BeforeAll
    static void load() throws Exception {
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        Assumptions.assumeTrue(Files.exists(dir.resolve("tekken.json")), "no tekken.json in " + dir);
        tokenizer = Mistral5Tokenizer.of(dir);
        try (InputStream in = Mistral5TokenizerTest.class.getResourceAsStream("/mistral/goldens.json")) {
            goldens = MAPPER.readTree(in);
        }
    }

    private static int[] ids(JsonNode node) {
        int[] out = new int[node.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = node.get(i).asInt();
        }
        return out;
    }

    @Test
    public void testGivenGoldenTextsThenIdsMatchMistralCommon() throws Exception {
        for (JsonNode g : goldens.get("texts")) {
            String text = g.get("text").asString();
            assertArrayEquals(ids(g.get("ids")), tokenizer.encode(text), text);
            assertEquals(text, tokenizer.tryDecode(ids(g.get("ids")), false), text);
        }
    }

    @Test
    public void testGivenGoldenDialogsThenIdsMatchMistralCommon() {
        var encoder = new MistralChatEncoder();
        int checked = 0;
        for (JsonNode d : goldens.get("dialogs")) {
            JsonNode request = d.get("request");
            List<Message> dialog = new ArrayList<>();
            for (JsonNode m : request.get("messages")) {
                dialog.add(message(m));
            }
            int[] actual = encoder.encodeIds(dialog, options(request), tokenizer::specialId, tokenizer::encode);
            assertArrayEquals(ids(d.get("ids")), actual,
                    () -> request + "\n expected " + tokenizer.decode(ids(d.get("ids")))
                            + "\n actual   " + tokenizer.decode(actual));
            checked++;
        }
        assertTrue(checked >= 18);
    }

    @Test
    public void testGivenReasoningEchoedInContentThenItIsAThinkChunk() {
        var encoder = new MistralChatEncoder();
        var echoed = List.of(Message.user("Hi"), Message.assistant("<think>why</think>yes"), Message.user("Bye"));
        var explicit = List.of(Message.user("Hi"), new Message(Role.assistant, List.of(new TextPart("yes")),
                null, null, null, "why"), Message.user("Bye"));
        assertEquals(encoder.encode(explicit, null), encoder.encode(echoed, null));
    }

    private static Message message(JsonNode m) {
        Role role = Role.valueOf(m.get("role").asString());
        List<ContentPart> parts = new ArrayList<>();
        String reasoning = null;
        JsonNode content = m.get("content");
        if (content.isString()) {
            parts.add(new TextPart(content.asString()));
        } else {
            for (JsonNode chunk : content) {
                if ("thinking".equals(chunk.get("type").asString())) {
                    reasoning = chunk.get("thinking").asString();
                } else {
                    parts.add(new TextPart(chunk.get("text").asString()));
                }
            }
        }
        List<ToolCall> calls = null;
        if (m.has("tool_calls")) {
            calls = new ArrayList<>();
            for (JsonNode c : m.get("tool_calls")) {
                calls.add(ToolCall.function(c.get("id").asString(), new FunctionCall(
                        c.get("function").get("name").asString(), c.get("function").get("arguments").asString())));
            }
        }
        return new Message(role, parts, calls, m.has("tool_call_id") ? m.get("tool_call_id").asString() : null,
                m.has("name") ? m.get("name").asString() : null, reasoning);
    }

    @SuppressWarnings("unchecked")
    private static ChatOptions options(JsonNode request) {
        ToolDefinition[] tools = null;
        if (request.has("tools")) {
            List<ToolDefinition> list = new ArrayList<>();
            for (JsonNode t : request.get("tools")) {
                JsonNode f = t.get("function");
                Map<String, Object> parameters = MAPPER.convertValue(f.get("parameters"), LinkedHashMap.class);
                list.add(ToolDefinition.function(new FunctionDefinition(
                        f.get("name").asString(), f.get("description").asString(), parameters)));
            }
            tools = list.toArray(ToolDefinition[]::new);
        }
        String effort = request.has("reasoning_effort") ? request.get("reasoning_effort").asString() : null;
        return new ChatOptions(tools, tools == null ? ToolChoice.NONE : ToolChoice.AUTO, true, null, effort, null);
    }
}
