/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation, either version 3 of
 * the License, or (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.qwen4;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.llm.ChatOptions;
import smile.llm.ContentPart;
import smile.llm.FunctionCall;
import smile.llm.FunctionDefinition;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.ToolCall;
import smile.llm.ToolChoice;
import smile.llm.ToolDefinition;
import smile.llm.VideoUrlPart;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The token ids of {@link Qwen4Tokenizer} against the checkpoint's own tokenizer and chat encoder: the 33 goldens of
 * {@code qwen4/gen_chat_goldens.py} and the 7 prompts of the vLLM oracle. Opt-in: {@code QWEN4_DIR} (a checkpoint directory with
 * {@code tokenizer-compat/}).
 *
 * @author Haifeng Li
 */
public class Qwen4TokenizerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<ContentPart> parts(JsonNode content) {
        List<ContentPart> out = new ArrayList<>();
        if (content == null || content.isNull()) {
            return out;
        }
        if (content.isString()) {
            out.add(new TextPart(content.asString()));
            return out;
        }
        for (JsonNode item : content) {
            switch (item.path("type").asString()) {
                case "text" -> out.add(new TextPart(item.get("text").asString()));
                case "image", "image_url" -> out.add(new ImageUrlPart("x"));
                case "video", "video_url" -> out.add(new VideoUrlPart("x"));
                default -> fail("unknown part " + item);
            }
        }
        return out;
    }

    private static String reasoning(JsonNode m) {
        JsonNode r = m.has("reasoning_content") ? m.get("reasoning_content") : m.get("reasoning");
        if (r == null || r.isNull()) {
            return null;
        }
        if (r.isString()) {
            return r.asString();
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode p : r) {
            sb.append(p.get("text").asString());
        }
        return sb.toString();
    }

    private static List<Message> messages(JsonNode array) throws Exception {
        List<Message> out = new ArrayList<>();
        for (JsonNode m : array) {
            String r = m.get("role").asString();
            Role role = "developer".equals(r) ? Role.system : Role.valueOf(r);
            List<ToolCall> calls = null;
            if (m.has("tool_calls")) {
                calls = new ArrayList<>();
                for (JsonNode c : m.get("tool_calls")) {
                    JsonNode fn = c.get("function");
                    JsonNode args = fn.get("arguments");
                    calls.add(ToolCall.function(c.get("id").asString(), new FunctionCall(fn.get("name").asString(),
                            args.isString() ? args.asString() : MAPPER.writeValueAsString(args))));
                }
            }
            String id = m.has("tool_call_id") ? m.get("tool_call_id").asString() : null;
            out.add(new Message(role, parts(m.get("content")), calls, id, null, reasoning(m)));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static ChatOptions options(JsonNode c) throws Exception {
        ToolDefinition[] tools = null;
        if (c.has("tools") && !c.get("tools").isNull()) {
            List<ToolDefinition> defs = new ArrayList<>();
            for (JsonNode t : c.get("tools")) {
                JsonNode fn = t.has("function") ? t.get("function") : t;
                Map<String, Object> params = MAPPER.readValue(MAPPER.writeValueAsString(fn.get("parameters")), Map.class);
                defs.add(ToolDefinition.function(new FunctionDefinition(
                        fn.get("name").asString(), fn.get("description").asString(), params)));
            }
            tools = defs.toArray(ToolDefinition[]::new);
        }
        ChatOptions options = new ChatOptions(tools, ToolChoice.AUTO, true);
        JsonNode o = c.get("options");
        if (o.has("reasoning_effort")) {
            options = options.withReasoningEffort(o.get("reasoning_effort").asString());
        }
        if (o.has("enable_thinking")) {
            options = options.withThinkingMode(o.get("enable_thinking").asBoolean()
                    ? ChatOptions.THINKING_ENABLED : ChatOptions.THINKING_DISABLED);
        }
        if (o.has("preserve_thinking")) {
            options = options.withPreserveThinking(o.get("preserve_thinking").asBoolean());
        }
        return options;
    }

    @Test
    public void testGivenGoldenDialogsWhenEncodedThenIdsMatchTheReferenceTokenizer() throws Exception {
        String dir = System.getenv("QWEN4_DIR");
        Assumptions.assumeTrue(dir != null, "set QWEN4_DIR");
        Qwen4Tokenizer tokenizer = Qwen4Tokenizer.of(dir);
        int checked = 0;
        try (InputStream in = Qwen4TokenizerTest.class.getResourceAsStream("/qwen4/chat_template_goldens.json")) {
            for (JsonNode c : MAPPER.readTree(in)) {
                if (c.has("error")) {
                    continue;
                }
                int[] expected = MAPPER.readValue(c.get("ids").toString(), int[].class);
                assertArrayEquals(expected, tokenizer.encodeDialog(messages(c.get("messages")), options(c)), c.get("name").asString());
                checked++;
            }
        }
        assertTrue(checked >= 30);
    }

    @Test
    public void testGivenOraclePromptsWhenEncodedThenIdsMatch() throws Exception {
        String dir = System.getenv("QWEN4_DIR");
        String oracle = System.getenv("QWEN4_ORACLE");
        Assumptions.assumeTrue(dir != null && oracle != null, "set QWEN4_DIR and QWEN4_ORACLE");
        Qwen4Tokenizer tokenizer = Qwen4Tokenizer.of(dir);
        JsonNode root = MAPPER.readTree(java.nio.file.Path.of(oracle).toFile());
        for (var e : root.properties()) {
            int[] expected = MAPPER.readValue(e.getValue().get("ids").toString(), int[].class);
            assertArrayEquals(expected, tokenizer.tokenizeSegment(e.getValue().get("text").asString(), true), e.getKey());
        }
        assertEquals(248046, tokenizer.stopTokens()[0]);
        assertEquals(248044, tokenizer.pad());
    }
}
