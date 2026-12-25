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
package smile.serve.chat;

import java.util.ArrayList;
import java.util.List;
import smile.llm.AudioUrlPart;
import smile.llm.ContentPart;
import smile.llm.FunctionCall;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.ToolCall;
import smile.llm.VideoUrlPart;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;

/**
 * Deserializes OpenAI-style chat messages: {@code content} may be a string or
 * an array of {@code text} / {@code image_url} / {@code video_url} parts.
 * Also accepts {@code tool_calls}, {@code tool_call_id}, and {@code name}.
 *
 * @author Haifeng Li
 */
public class MessageDeserializer extends ValueDeserializer<Message> {
    @Override
    public Message deserialize(JsonParser p, DeserializationContext ctxt) {
        JsonNode node = ctxt.readTree(p);
        String roleStr = node.path("role").asString("user");
        Role role = switch (roleStr) {
            case "system" -> Role.system;
            case "assistant" -> Role.assistant;
            case "tool", "ipython" -> Role.tool;
            default -> Role.user;
        };

        List<ToolCall> toolCalls = parseToolCalls(node.get("tool_calls"), ctxt);
        String toolCallId = node.hasNonNull("tool_call_id") ? node.get("tool_call_id").asString() : null;
        String name = node.hasNonNull("name") ? node.get("name").asString() : null;
        // reasoning of an assistant turn: OpenAI-compatible servers send reasoning_content (vLLM also reasoning)
        String reasoning = node.hasNonNull("reasoning_content") && node.get("reasoning_content").isString()
                ? node.get("reasoning_content").asString()
                : node.hasNonNull("reasoning") && node.get("reasoning").isString() ? node.get("reasoning").asString() : null;

        JsonNode content = node.get("content");
        List<ContentPart> parts;
        if (content == null || content.isNull()) {
            if ((toolCalls != null && !toolCalls.isEmpty())
                    || (toolCallId != null && !toolCallId.isBlank())) {
                parts = List.of();
            } else {
                return ctxt.reportInputMismatch(this, "message content required");
            }
        } else if (content.isString()) {
            parts = List.of(new TextPart(content.asString()));
        } else if (content.isArray()) {
            parts = parseParts(content, ctxt);
            if (parts.isEmpty() && (toolCalls == null || toolCalls.isEmpty())
                    && (toolCallId == null || toolCallId.isBlank())) {
                return ctxt.reportInputMismatch(this, "message content parts empty");
            }
        } else {
            return ctxt.reportInputMismatch(this, "message content must be a string or array");
        }
        return new Message(role, parts, toolCalls, toolCallId, name, role == Role.assistant ? reasoning : null);
    }

    private static List<ContentPart> parseParts(JsonNode content, DeserializationContext ctxt) {
        List<ContentPart> parts = new ArrayList<>();
        for (JsonNode part : content) {
            String type = part.path("type").asString("");
            switch (type) {
                case "text" -> parts.add(new TextPart(part.path("text").asString("")));
                case "image_url" -> {
                    String url = part.path("image_url").path("url").asString(null);
                    if (url == null || url.isBlank()) {
                        url = part.path("url").asString(null);
                    }
                    if (url == null || url.isBlank()) {
                        return ctxt.reportInputMismatch(Message.class, "image_url.url required");
                    }
                    parts.add(new ImageUrlPart(url));
                }
                case "video_url" -> {
                    String url = part.path("video_url").path("url").asString(null);
                    if (url == null || url.isBlank()) {
                        url = part.path("url").asString(null);
                    }
                    if (url == null || url.isBlank()) {
                        return ctxt.reportInputMismatch(Message.class, "video_url.url required");
                    }
                    Double fps = null;
                    if (part.path("video_url").has("fps")) {
                        fps = part.path("video_url").path("fps").asDouble();
                    }
                    parts.add(new VideoUrlPart(url, fps));
                }
                case "audio_url" -> {
                    String url = part.path("audio_url").path("url").asString(null);
                    if (url == null || url.isBlank()) {
                        url = part.path("url").asString(null);
                    }
                    if (url == null || url.isBlank()) {
                        return ctxt.reportInputMismatch(Message.class, "audio_url.url required");
                    }
                    parts.add(new AudioUrlPart(url));
                }
                default -> {
                    if (part.has("text")) {
                        parts.add(new TextPart(part.path("text").asString("")));
                    }
                }
            }
        }
        return parts;
    }

    private static List<ToolCall> parseToolCalls(JsonNode node, DeserializationContext ctxt) {
        if (node == null || node.isNull() || !node.isArray() || node.isEmpty()) {
            return null;
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode call : node) {
            String id = call.path("id").asString(null);
            if (id == null || id.isBlank()) {
                return ctxt.reportInputMismatch(Message.class, "tool_calls[].id required");
            }
            String type = call.path("type").asString("function");
            JsonNode fn = call.path("function");
            String fnName = fn.path("name").asString(null);
            if (fnName == null || fnName.isBlank()) {
                return ctxt.reportInputMismatch(Message.class, "tool_calls[].function.name required");
            }
            String arguments = fn.has("arguments") && !fn.get("arguments").isNull()
                    ? (fn.get("arguments").isString()
                        ? fn.get("arguments").asString()
                        : fn.get("arguments").toString())
                    : "{}";
            calls.add(new ToolCall(id, type, new FunctionCall(fnName, arguments)));
        }
        return calls;
    }
}
