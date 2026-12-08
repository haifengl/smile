/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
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
package smile.llm.template;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import smile.llm.AudioUrlPart;
import smile.llm.ChatOptions;
import smile.llm.ContentPart;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.ToolCall;
import smile.llm.ToolDefinition;
import smile.llm.VideoUrlPart;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Qwen4 chat protocol encoder, a port of the checkpoint's {@code encoding_qwen4.py}. The conversation becomes a list of
 * {@link Segment}s: protocol delimiters ({@code <|im_start|>}, {@code <think>}, {@code <tool_call>}, the vision
 * placeholders) are segments that may contain control tokens, everything the user, the model or a tool wrote is a data
 * segment whose text is tokenized as plain text, so data cannot inject control tokens.
 *
 * <p>Layout: an optional {@code system} turn {@code "Reasoning effort is set to <effort>."} (it also carries the tool
 * block when tools are given and no other system turn comes first), the turns as {@code <|im_start|>role\n...<|im_end|>\n},
 * assistant turns as {@code <think>reasoning</think>content<tool_call>...</tool_call><|im_end|>\n}, tool results as
 * {@code <|im_start|>tool\ncontent\n<|im_end|>\n}, and the generation prompt {@code <|im_start|>assistant\n<think>}
 * (followed by {@code </think>} when the effort is {@code off}).
 *
 * @author Haifeng Li
 */
public class Qwen4ChatEncoder {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** The reasoning efforts the model understands. */
    public static final List<String> EFFORTS = List.of("xhigh", "high", "low", "off");

    /** Constructor. */
    public Qwen4ChatEncoder() {
    }

    /**
     * One chunk of the rendered conversation.
     *
     * @param text         the text.
     * @param allowSpecial whether control-token strings in it stand for control tokens (protocol scaffolding);
     *                     {@code false} for data.
     */
    public record Segment(String text, boolean allowSpecial) { }

    /** Tokenizes one segment. */
    @FunctionalInterface
    public interface SegmentTokenizer {
        /**
         * Tokenizes a segment.
         *
         * @param text         the text.
         * @param allowSpecial whether control-token strings are recognised.
         * @return token ids.
         */
        int[] tokenize(String text, boolean allowSpecial);
    }

    private static final String IM_START = "<|im_start|>";
    private static final String IM_END = "<|im_end|>";
    private static final String TOOL_CALL_O = "<tool_call>";
    private static final String TOOL_CALL_C = "</tool_call>";
    private static final String THINK_O = "<think>";
    private static final String THINK_C = "</think>";
    private static final String IMAGE = "<|vision_start|><|image_pad|><|vision_end|>";
    private static final String VIDEO = "<|vision_start|><|video_pad|><|vision_end|>";
    private static final String AUDIO = "<|audio_start|><|audio_pad|><|audio_end|>";

    /**
     * Resolves {@code enable_thinking} and {@code reasoning_effort} to the effective effort (the encoder's
     * {@code THINKING_MAPPING}).
     *
     * @param enableThinking {@code true}, {@code false} or {@code null}.
     * @param effort         {@code xhigh}, {@code high}, {@code low}, {@code off} or {@code null} (also {@code none} = off,
     *                       {@code minimal} = low, {@code medium} = high, {@code max} = xhigh).
     * @return the effective effort.
     * @throws IllegalArgumentException for an unknown effort or a conflicting pair.
     */
    public static String effectiveEffort(Boolean enableThinking, String effort) {
        // the OpenAI-style levels map to the nearest of the four the model knows
        if (effort != null) {
            effort = switch (effort) {
                case "none" -> "off";
                case "minimal" -> "low";
                case "medium" -> "high";
                case "max" -> "xhigh";
                default -> effort;
            };
        }
        if (effort != null && !EFFORTS.contains(effort)) {
            throw new IllegalArgumentException("unsupported reasoning_effort value: '" + effort
                    + "', expected one of " + EFFORTS);
        }
        String result;
        if (enableThinking == null) {
            result = effort == null ? "high" : effort;
        } else if (enableThinking) {
            result = effort == null ? "high" : "off".equals(effort) ? null : effort;
        } else {
            result = effort == null || "off".equals(effort) ? "off" : null;
        }
        if (result == null) {
            throw new IllegalArgumentException("conflict thinking settings: enable_thinking=" + enableThinking
                    + " reasoning_effort=" + effort);
        }
        return result;
    }

    /**
     * Encodes a conversation.
     *
     * @param dialog              the messages.
     * @param options             chat options (tools, thinking mode, reasoning effort, preserve thinking); may be {@code null}.
     * @param addGenerationPrompt whether to open the assistant turn.
     * @return the segments.
     */
    public List<Segment> encode(List<Message> dialog, ChatOptions options, boolean addGenerationPrompt) {
        ChatOptions opts = options == null ? ChatOptions.NONE : options;
        Boolean enable = ChatOptions.THINKING_ENABLED.equals(opts.thinkingMode()) ? Boolean.TRUE
                : ChatOptions.THINKING_DISABLED.equals(opts.thinkingMode()) ? Boolean.FALSE : null;
        String effort = effectiveEffort(enable, opts.reasoningEffort());
        boolean preserve = opts.preserveThinking() == null || opts.preserveThinking();

        List<Message> msgs = normalize(dialog, preserve);
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolDefinition t : opts.toolsForTemplate()) {
            tools.add(toolMap(t));
        }

        List<Segment> segs = new ArrayList<>();
        // the effort instruction is a system turn of its own; it also hosts the tool block
        boolean effortTurn = true;
        for (int i = -1; i < msgs.size(); i++) {
            if (i < 0) {
                renderSystem(segs, "Reasoning effort is set to " + effort + ".", tools);
                continue;
            }
            Message m = msgs.get(i);
            switch (m.role()) {
                case system -> renderSystem(segs, content(m), List.of());
                case user -> {
                    sp(segs, IM_START + "user\n");
                    renderContent(segs, m);
                    sp(segs, IM_END + "\n");
                }
                case assistant -> renderAssistant(segs, m);
                case tool -> {
                    sp(segs, IM_START + "tool\n");
                    renderContent(segs, m);
                    sp(segs, "\n" + IM_END + "\n");
                }
            }
        }
        if (addGenerationPrompt) {
            sp(segs, IM_START + "assistant\n");
            sp(segs, THINK_O);
            if ("off".equals(effort)) {
                sp(segs, THINK_C);
            }
        }
        return segs;
    }

    /**
     * Encodes a conversation to token ids.
     *
     * @param dialog              the messages.
     * @param options             chat options; may be {@code null}.
     * @param addGenerationPrompt whether to open the assistant turn.
     * @param tokenizer           tokenizes one segment.
     * @return token ids.
     */
    public int[] encodeIds(List<Message> dialog, ChatOptions options, boolean addGenerationPrompt, SegmentTokenizer tokenizer) {
        List<Integer> ids = new ArrayList<>();
        for (Segment s : encode(dialog, options, addGenerationPrompt)) {
            for (int id : tokenizer.tokenize(s.text(), s.allowSpecial())) {
                ids.add(id);
            }
        }
        return ids.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * Renders the conversation as one string (for debugging and tests).
     *
     * @param dialog              the messages.
     * @param options             chat options; may be {@code null}.
     * @param addGenerationPrompt whether to open the assistant turn.
     * @return the text.
     */
    public String renderString(List<Message> dialog, ChatOptions options, boolean addGenerationPrompt) {
        StringBuilder sb = new StringBuilder();
        for (Segment s : encode(dialog, options, addGenerationPrompt)) {
            sb.append(s.text());
        }
        return sb.toString();
    }

    private static void sp(List<Segment> segs, String text) {
        if (!text.isEmpty()) {
            segs.add(new Segment(text, true));
        }
    }

    private static void dt(List<Segment> segs, String text) {
        if (!text.isEmpty()) {
            segs.add(new Segment(text, false));
        }
    }

    private static String content(Message m) {
        StringBuilder sb = new StringBuilder();
        for (ContentPart p : m.parts()) {
            if (p instanceof TextPart t) {
                sb.append(t.text());
            }
        }
        return sb.toString();
    }

    private static void renderSystem(List<Segment> segs, String text, List<Map<String, Object>> tools) {
        sp(segs, IM_START + "system\n");
        dt(segs, text);
        if (!tools.isEmpty()) {
            if (!text.isEmpty()) {
                sp(segs, "\n\n");
            }
            sp(segs, "# Tools\n\nYou may call one or more functions to assist with the user query.\n\n"
                    + "You are provided with function signatures within <tools></tools> XML tags:\n<tools>\n");
            for (Map<String, Object> t : tools) {
                dt(segs, PyJson.dumps(t));
                sp(segs, "\n");
            }
            sp(segs, "</tools>\n\nIf you choose to call a function, use exactly this format:\n");
            sp(segs, TOOL_CALL_O + "\n");
            dt(segs, "<function={function-name}>\n<parameter={parameter-name}>\n{parameter-value}\n</parameter>\n</function>\n");
            sp(segs, TOOL_CALL_C);
        }
        sp(segs, IM_END + "\n");
    }

    private static void renderContent(List<Segment> segs, Message m) {
        for (ContentPart p : m.parts()) {
            switch (p) {
                case TextPart t -> dt(segs, t.text());
                case ImageUrlPart ignored -> sp(segs, IMAGE);
                case VideoUrlPart ignored -> sp(segs, VIDEO);
                case AudioUrlPart ignored -> sp(segs, AUDIO);
            }
        }
    }

    private void renderAssistant(List<Segment> segs, Message m) {
        sp(segs, IM_START + "assistant\n");
        List<Segment> block = new ArrayList<>();
        renderContent(block, m);
        // canonicalise the outer data boundaries of the content, stopping at the first media segment
        for (int i = 0; i < block.size(); i++) {
            Segment s = block.get(i);
            if (s.text().isEmpty()) {
                continue;
            }
            if (s.allowSpecial()) {
                break;
            }
            String t = PyJson.lstrip(s.text());
            block.set(i, new Segment(t, false));
            if (!t.isEmpty()) {
                break;
            }
        }
        for (int i = block.size() - 1; i >= 0; i--) {
            Segment s = block.get(i);
            if (s.text().isEmpty()) {
                continue;
            }
            if (s.allowSpecial()) {
                break;
            }
            String t = PyJson.rstrip(s.text());
            block.set(i, new Segment(t, false));
            if (!t.isEmpty()) {
                break;
            }
        }
        String reasoning = m.reasoning() == null ? "" : PyJson.strip(m.reasoning());
        sp(segs, THINK_O);
        dt(segs, reasoning);
        sp(segs, THINK_C);
        for (Segment s : block) {
            if (!s.text().isEmpty()) {
                segs.add(s);
            }
        }
        List<ToolCall> calls = m.toolCalls();
        if (calls != null) {
            for (ToolCall call : calls) {
                sp(segs, TOOL_CALL_O + "\n");
                StringBuilder body = new StringBuilder("<function=").append(call.function().name()).append(">\n");
                for (Map.Entry<String, Object> e : arguments(call.function().arguments())) {
                    body.append("<parameter=").append(e.getKey()).append(">\n").append(asText(e.getValue()))
                            .append("\n</parameter>\n");
                }
                body.append("</function>\n");
                dt(segs, body.toString());
                sp(segs, TOOL_CALL_C);
            }
        }
        sp(segs, IM_END);
        sp(segs, "\n");
    }

    private static String asText(Object v) {
        return v instanceof String s ? s : PyJson.dumps(v);
    }

    /** The ordered (key, value) pairs of a call's arguments: a JSON object, or a list of objects. */
    private static List<Map.Entry<String, Object>> arguments(String json) {
        List<Map.Entry<String, Object>> pairs = new ArrayList<>();
        if (json == null || PyJson.strip(json).isEmpty()) {
            return pairs;
        }
        Object parsed;
        try {
            parsed = MAPPER.readValue(json, Object.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("tool arguments not valid JSON: " + json);
        }
        if (parsed instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                pairs.add(new java.util.AbstractMap.SimpleEntry<>(String.valueOf(e.getKey()), e.getValue()));
            }
        } else if (parsed instanceof List<?> list) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> map)) {
                    throw new IllegalArgumentException("list argument element must be dict, got " + item);
                }
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    pairs.add(new java.util.AbstractMap.SimpleEntry<>(String.valueOf(e.getKey()), e.getValue()));
                }
            }
        } else {
            throw new IllegalArgumentException("unsupported arguments type: " + parsed);
        }
        return pairs;
    }

    private static Map<String, Object> toolMap(ToolDefinition tool) {
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", tool.function().name());
        if (tool.function().description() != null) {
            fn.put("description", tool.function().description());
        }
        if (tool.function().parameters() != null) {
            fn.put("parameters", tool.function().parameters());
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", "function");
        t.put("function", fn);
        return t;
    }

    /** Drops earlier reasoning when asked and puts each run of tool results in the order of the calls. */
    private static List<Message> normalize(List<Message> dialog, boolean preserve) {
        List<Message> msgs = new ArrayList<>(dialog);
        if (!preserve) {
            int lastUser = -1;
            for (int i = 0; i < msgs.size(); i++) {
                if (msgs.get(i).role() == Role.user) {
                    lastUser = i;
                }
            }
            for (int i = 0; i < msgs.size(); i++) {
                Message m = msgs.get(i);
                if (i < lastUser && m.role() == Role.assistant) {
                    msgs.set(i, new Message(m.role(), m.parts(), m.toolCalls(), m.toolCallId(), m.name(), ""));
                }
            }
        }
        return reorderToolResults(msgs);
    }

    private static List<Message> reorderToolResults(List<Message> messages) {
        List<Message> out = new ArrayList<>();
        Map<String, Integer> positions = new HashMap<>();
        int i = 0;
        int n = messages.size();
        while (i < n) {
            Message m = messages.get(i);
            if (m.role() == Role.assistant) {
                positions = new HashMap<>();
                List<ToolCall> calls = m.toolCalls();
                if (calls != null) {
                    int pos = 0;
                    for (ToolCall c : calls) {
                        pos++;
                        if (c.id() != null) {
                            positions.putIfAbsent(c.id(), pos);
                        }
                    }
                }
                out.add(m);
                i++;
                continue;
            }
            if (m.role() != Role.tool) {
                out.add(m);
                i++;
                continue;
            }
            List<Message> run = new ArrayList<>();
            List<Integer> order = new ArrayList<>();
            boolean unresolved = false;
            while (i < n && messages.get(i).role() == Role.tool) {
                Message tm = messages.get(i);
                Integer pos = tm.toolCallId() == null ? null : positions.get(tm.toolCallId());
                if (pos == null) {
                    unresolved = true;
                }
                run.add(tm);
                order.add(pos == null ? 0 : pos);
                i++;
            }
            if (unresolved) {
                out.addAll(run);
            } else {
                Integer[] idx = new Integer[run.size()];
                for (int k = 0; k < idx.length; k++) {
                    idx[k] = k;
                }
                java.util.Arrays.sort(idx, (a, b) -> order.get(a).equals(order.get(b)) ? Integer.compare(a, b)
                        : Integer.compare(order.get(a), order.get(b)));
                for (int k : idx) {
                    out.add(run.get(k));
                }
            }
        }
        return out;
    }
}
