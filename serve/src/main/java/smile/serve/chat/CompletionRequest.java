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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.llm.ChatOptions;
import smile.llm.FunctionDefinition;
import smile.llm.Message;
import smile.llm.ToolChoice;
import smile.llm.ToolDefinition;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * JSON body for a {@code POST /chat/completions} request.
 * Field names are mapped to/from snake_case by Jackson.
 *
 * @author Haifeng Li
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class CompletionRequest {
    /**
     * Model id to use. When {@code null}, blank, or omitted, the loaded chat
     * model is used. When set, must equal the loaded model id (Hugging Face
     * repo id or local directory name from {@code smile.chat.model}).
     */
    public String model;
    /** Optional ID of an existing conversation to append to ({@code conv_<id>}). */
    public String conversation;
    /** The ordered list of dialog messages. Must not be {@code null}. */
    @JsonDeserialize(contentUsing = MessageDeserializer.class)
    public Message[] messages;
    /**
     * Maximum number of new tokens to generate. Prefer
     * {@link #maxCompletionTokens} when both are set. When neither is set,
     * {@link #resolveMaxTokens(int, int)} uses remaining context
     * ({@code maxSeqLen - promptLen}). Explicit values are still capped so
     * {@code promptLen + max_tokens <= maxSeqLen}.
     */
    public Integer maxTokens;
    /**
     * OpenAI alias for {@link #maxTokens} ({@code max_completion_tokens}).
     * Takes precedence when non-null.
     */
    public Integer maxCompletionTokens;
    /**
     * Sampling temperature; higher values → more random, {@code 0} is greedy. When {@code null} or
     * omitted the server default applies ({@link SamplingDefaults}: {@code smile.chat.temperature},
     * else the checkpoint's {@code generation_config.json}, else {@code 1.0}).
     */
    public Double temperature;
    /**
     * Nucleus-sampling top-p threshold, in {@code (0, 1]}. When {@code null} or omitted the server
     * default applies (same sources as {@link #temperature}; {@code 1.0} = no truncation).
     */
    public Double topP;
    /**
     * Min-p threshold in {@code [0, 1]}: tokens less likely than this times the most likely token are not sampled.
     * {@code null} or {@code 0} is off. Needs a local model served by the inference engine.
     */
    public Double minP;
    /** Whether to include log-probabilities in the response. Default: {@code false}. */
    public boolean logprobs = false;
    /** Random seed for reproducible generation ({@code 0} = non-deterministic). */
    public long seed = 0;
    /**
     * When {@code true}, respond with SSE token chunks.
     * When {@code false} or omitted (OpenAI default), respond with a single
     * OpenAI {@code chat.completion} JSON body.
     */
    public Boolean stream = Boolean.FALSE;
    /**
     * OpenAI {@code stream_options}. With {@code {"include_usage": true}} a streaming response ends with one more chunk,
     * before {@code [DONE]}, whose {@code choices} is empty and whose {@code usage} holds the token counts.
     */
    public StreamOptions streamOptions;
    /** OpenAI tools array; may be {@code null}. */
    public JsonNode tools;
    /**
     * OpenAI {@code tool_choice}: {@code "auto"}|{@code "none"}|{@code "required"}
     * or {@code {"type":"function","function":{"name":"…"}}}.
     */
    public JsonNode toolChoice;
    /** Whether parallel tool calls are allowed. Default: {@code true}. */
    public Boolean parallelToolCalls;
    /**
     * Thinking mode for models whose chat template supports it: {@code "enabled"}, {@code "disabled"},
     * {@code "adaptive"}, or an object {@code {"type": "..."}}.
     */
    public JsonNode thinking;
    /**
     * vLLM-style template arguments: {@code thinking_mode}, {@code enable_thinking} (boolean), {@code reasoning_effort}
     * and {@code preserve_thinking} are honored when the matching top-level field is absent.
     */
    public JsonNode chatTemplateKwargs;
    /**
     * Reasoning effort for templates that support it (Qwen3.8): {@code xhigh} (alias {@code high}), {@code medium} or
     * {@code low}. Ignored by models whose template has no such setting.
     */
    public String reasoningEffort;
    /** Keep earlier turns' reasoning in the prompt (Qwen3.8 {@code preserve_thinking}); template default when absent. */
    public Boolean preserveThinking;

    /**
     * Returns {@code true} when the client set {@code max_completion_tokens}
     * or {@code max_tokens}.
     */
    public boolean hasExplicitMaxTokens() {
        return maxCompletionTokens != null || maxTokens != null;
    }

    /**
     * Resolves max new tokens to generate.
     *
     * <p>{@code max_completion_tokens} wins when set; otherwise {@code max_tokens};
     * otherwise remaining context {@code max(0, maxSeqLen - promptLen)}.
     * In all cases the result is capped so
     * {@code promptLen + result <= maxSeqLen}.
     *
     * @param maxSeqLen configured max model / context length (already resolved;
     *                  never {@code 0} after model load).
     * @param promptLen chat-templated prompt token count.
     * @return non-negative max new tokens ({@code 0} when the prompt already
     *         fills the context window).
     */
    public int resolveMaxTokens(int maxSeqLen, int promptLen) {
        int remaining = Math.max(0, maxSeqLen - promptLen);
        int requested;
        if (maxCompletionTokens != null) {
            requested = maxCompletionTokens;
        } else if (maxTokens != null) {
            requested = maxTokens;
        } else {
            requested = remaining;
        }
        if (requested < 0) {
            requested = 0;
        }
        return Math.min(requested, remaining);
    }

    /** The {@code stream_options} object ({@code include_usage}; unknown options are ignored). */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class StreamOptions {
        /** Whether the stream ends with a chunk carrying the token usage. */
        public Boolean includeUsage;
    }

    /** @return whether a streaming response must end with a usage chunk ({@code stream_options.include_usage}). */
    public boolean includeUsage() {
        return streamOptions != null && Boolean.TRUE.equals(streamOptions.includeUsage);
    }

    /**
     * Whether this request should use SSE streaming.
     *
     * <p>{@code null} is treated as {@code false} (OpenAI default).
     *
     * @return {@code true} for SSE; {@code false} for a single JSON completion.
     */
    public boolean isStream() {
        return Boolean.TRUE.equals(stream);
    }

    /**
     * Converts OpenAI tool fields into internal {@link ChatOptions}.
     *
     * @return chat options (never {@code null}).
     */
    public ChatOptions toChatOptions() {
        ToolDefinition[] defs = parseTools(tools);
        ToolChoice choice = parseToolChoice(toolChoice);
        boolean parallel = parallelToolCalls == null || parallelToolCalls;
        if ((defs == null || defs.length == 0)
                && (choice instanceof ToolChoice.Required || choice instanceof ToolChoice.Named)) {
            throw new IllegalArgumentException("tool_choice requires a non-empty tools array");
        }
        return new ChatOptions(defs, choice, parallel, resolveThinkingMode(), resolveReasoningEffort(),
                resolvePreserveThinking());
    }

    private JsonNode templateKwarg(String name) {
        if (chatTemplateKwargs != null && chatTemplateKwargs.isObject()) {
            JsonNode node = chatTemplateKwargs.get(name);
            return node == null || node.isNull() ? null : node;
        }
        return null;
    }

    /**
     * Resolves {@code reasoning_effort} from the top-level field or {@code chat_template_kwargs}.
     *
     * @return {@code none}, {@code off} (Qwen4), {@code minimal}, {@code low}, {@code medium}, {@code high}, {@code xhigh}, {@code max}, a
     *         number in [0, 0.99] (Inkling-2 renders all of them; Qwen3.8 reads {@code high} as {@code xhigh} and rejects
     *         the rest), or {@code null} when unspecified.
     * @throws IllegalArgumentException for any other value.
     */
    String resolveReasoningEffort() {
        String effort = reasoningEffort;
        if (effort == null || effort.isBlank()) {
            JsonNode node = templateKwarg("reasoning_effort");
            effort = node == null ? null : node.asString("");
        }
        if (effort == null || effort.isBlank()) {
            return null;
        }
        String key = effort.trim().toLowerCase(java.util.Locale.ROOT);
        switch (key) {
            case "none", "off", "minimal", "low", "medium", "high", "xhigh", "max" -> {
                return key;
            }
            default -> {
                try {
                    double v = Double.parseDouble(key);
                    if (v >= 0.0 && v <= 0.99) {
                        return key;
                    }
                } catch (NumberFormatException ignored) {
                    // falls through to the error
                }
                throw new IllegalArgumentException("reasoning_effort must be none, off, minimal, low, medium, high, xhigh, max "
                        + "or a number in [0, 0.99], got '" + effort + "'");
            }
        }
    }

    /**
     * Resolves {@code preserve_thinking} from the top-level field or {@code chat_template_kwargs}.
     *
     * @return the preference, or {@code null} for the template default.
     */
    Boolean resolvePreserveThinking() {
        if (preserveThinking != null) {
            return preserveThinking;
        }
        JsonNode node = templateKwarg("preserve_thinking");
        return node == null ? null : node.asBoolean();
    }

    /**
     * Resolves the requested thinking mode from {@code thinking} or {@code chat_template_kwargs.thinking_mode}.
     *
     * @return {@code enabled}, {@code disabled}, {@code adaptive}, or {@code null} when unspecified.
     * @throws IllegalArgumentException for any other value.
     */
    String resolveThinkingMode() {
        JsonNode node = thinking;
        if (node != null && node.isObject()) {
            node = node.get("type");
        }
        if ((node == null || node.isNull()) && chatTemplateKwargs != null && chatTemplateKwargs.isObject()) {
            node = chatTemplateKwargs.get("thinking_mode");
        }
        if ((node == null || node.isNull()) && templateKwarg("enable_thinking") != null) {
            // vLLM / transformers spelling: a boolean
            return templateKwarg("enable_thinking").asBoolean() ? "enabled" : "disabled";
        }
        if (node == null || node.isNull()) {
            return null;
        }
        String mode = node.asString("").trim().toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "enabled", "disabled", "adaptive" -> mode;
            default -> throw new IllegalArgumentException(
                    "thinking must be enabled, disabled or adaptive, got '" + node.asString("") + "'");
        };
    }

    static ToolDefinition[] parseTools(JsonNode toolsNode) {
        if (toolsNode == null || toolsNode.isNull() || !toolsNode.isArray() || toolsNode.isEmpty()) {
            return null;
        }
        List<ToolDefinition> list = new ArrayList<>();
        for (JsonNode tool : toolsNode) {
            String type = tool.path("type").asString("function");
            JsonNode fn = tool.path("function");
            String name = fn.path("name").asString(null);
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("tool.function.name required");
            }
            String description = fn.has("description") && !fn.get("description").isNull()
                    ? fn.get("description").asString() : null;
            Map<String, Object> parameters = null;
            if (fn.has("parameters") && !fn.get("parameters").isNull()) {
                parameters = jsonToMap(fn.get("parameters"));
            }
            list.add(new ToolDefinition(type, new FunctionDefinition(name, description, parameters)));
        }
        return list.toArray(ToolDefinition[]::new);
    }

    static ToolChoice parseToolChoice(JsonNode node) {
        if (node == null || node.isNull()) {
            return ToolChoice.AUTO;
        }
        if (node.isString()) {
            return switch (node.asString()) {
                case "none" -> ToolChoice.NONE;
                case "required" -> ToolChoice.REQUIRED;
                default -> ToolChoice.AUTO;
            };
        }
        if (node.isObject()) {
            String type = node.path("type").asString("");
            if ("function".equals(type)) {
                String name = node.path("function").path("name").asString(null);
                if (name == null || name.isBlank()) {
                    throw new IllegalArgumentException("tool_choice.function.name required");
                }
                return new ToolChoice.Named(name);
            }
        }
        return ToolChoice.AUTO;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> jsonToMap(JsonNode node) {
        if (node == null || !node.isObject()) {
            return Map.of();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> e = fields.next();
            map.put(e.getKey(), jsonToJava(e.getValue()));
        }
        return map;
    }

    private static Object jsonToJava(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isString()) {
            return node.asString();
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isIntegralNumber()) {
            return node.asLong();
        }
        if (node.isFloatingPointNumber()) {
            return node.asDouble();
        }
        if (node.isArray()) {
            List<Object> list = new ArrayList<>();
            for (JsonNode child : node) {
                list.add(jsonToJava(child));
            }
            return list;
        }
        if (node.isObject()) {
            return jsonToMap(node);
        }
        return node.asString();
    }
}
