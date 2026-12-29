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
package smile.llm.tool;

import smile.llm.ChatCompletion;
import smile.llm.ChatOptions;
import smile.llm.FinishReason;

/**
 * Applies a {@link ToolCallParser} to a completed generation when options
 * request tool-call parsing, and always sanitizes visible assistant text.
 *
 * @author Haifeng Li
 */
public final class ToolCallPostProcessor {
    private static final ToolCallParser QWEN3_XML = new Qwen3XmlToolCallParser();
    private static final ToolCallParser JSON = new JsonToolCallParser();
    /** A GLM call without arguments: {@code <tool_call>name</tool_call>}. */
    private static final java.util.regex.Pattern GLM_NO_ARGS = java.util.regex.Pattern.compile(
            "<tool_call>\\s*[A-Za-z_][\\w.\\-]*\\s*</tool_call>");

    private ToolCallPostProcessor() {}

    /**
     * Rewrites content / finish reason / toolCalls from the parser when tools
     * are enabled; always strips think / tool / chat-special markup from
     * visible content.
     *
     * @param completion raw generation result.
     * @param options    chat options; may be {@code null}.
     * @return possibly rewritten completion.
     */
    public static ChatCompletion apply(ChatCompletion completion, ChatOptions options) {
        if (completion == null) {
            return null;
        }
        boolean parseTools = options != null && options.parseToolCalls();
        if (!parseTools) {
            String cleaned = AssistantTextSanitizer.sanitize(completion.content());
            if (cleaned == null) {
                cleaned = "";
            }
            if (cleaned.equals(completion.content())) {
                return completion;
            }
            return new ChatCompletion(
                    completion.model(),
                    cleaned,
                    completion.promptTokens(),
                    completion.completionTokens(),
                    completion.reason(),
                    completion.logprobs(),
                    completion.toolCalls());
        }

        boolean lengthLimited = completion.reason() == FinishReason.length;
        String raw = completion.content() == null ? "" : completion.content();
        ParseResult parsed = parseToolCalls(raw, lengthLimited, options.tools());
        if (parsed.hasToolCalls()) {
            // Visible content is only the optional prefix before tool calls
            // (already think-stripped by the parser); never return raw XML.
            String visible = AssistantTextSanitizer.sanitize(parsed.content());
            return new ChatCompletion(
                    completion.model(),
                    visible == null ? "" : visible,
                    completion.promptTokens(),
                    completion.completionTokens(),
                    FinishReason.tool_calls,
                    completion.logprobs(),
                    parsed.toolCalls());
        }

        String cleaned = AssistantTextSanitizer.sanitize(completion.content());
        if (cleaned == null) {
            cleaned = "";
        }
        FinishReason reason = lengthLimited ? FinishReason.length : completion.reason();
        return new ChatCompletion(
                completion.model(),
                cleaned,
                completion.promptTokens(),
                completion.completionTokens(),
                reason,
                completion.logprobs(),
                null);
    }

    private static ParseResult parseToolCalls(String raw, boolean lengthLimited,
                                              smile.llm.ToolDefinition[] tools) {
        if (raw.contains(MiniMaxToolCallParser.NS + "<tool_call>")) {
            ParseResult minimax = new MiniMaxToolCallParser(tools).parse(raw, lengthLimited);
            if (minimax.hasToolCalls()) {
                return minimax;
            }
        }
        if (raw.contains("[TOOL_CALLS]")) {
            ParseResult mistral = new MistralToolCallParser().parse(raw, lengthLimited);
            if (mistral.hasToolCalls()) {
                return mistral;
            }
        }
        if (raw.contains("<function=")) {
            ParseResult qwen = QWEN3_XML.parse(raw, lengthLimited);
            if (qwen.hasToolCalls()) {
                return qwen;
            }
        }
        if (raw.contains("<arg_key>") || GLM_NO_ARGS.matcher(raw).find()) {
            ParseResult glm = new GlmToolCallParser(tools).parse(raw, lengthLimited);
            if (glm.hasToolCalls()) {
                return glm;
            }
        }
        ParseResult json = JSON.parse(raw, lengthLimited);
        if (json.hasToolCalls()) {
            return json;
        }
        if (raw.contains("<tool_call>")) {
            return QWEN3_XML.parse(raw, lengthLimited);
        }
        return json;
    }
}
