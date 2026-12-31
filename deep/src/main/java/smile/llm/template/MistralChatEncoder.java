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
package smile.llm.template;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import smile.llm.ChatOptions;
import smile.llm.ContentPart;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.ToolCall;
import smile.llm.ToolDefinition;
import smile.util.IntArrayList;
import tools.jackson.databind.ObjectMapper;

/**
 * The Mistral v15 instruction format, token for token as {@code mistral-common} builds it (the golden test compares).
 *
 * <p>The prompt is {@code <s>}, then per turn: {@code [SYSTEM_PROMPT]..[/SYSTEM_PROMPT]};
 * {@code [INST]..[/INST]}, the first one preceded by {@code [AVAILABLE_TOOLS]..[/AVAILABLE_TOOLS]} and
 * {@code [MODEL_SETTINGS]{"reasoning_effort": ..}[/MODEL_SETTINGS]}; for the assistant
 * {@code [THINK]..[/THINK]}, the text, {@code [TOOL_CALLS]name[ARGS]{..}} per call and {@code </s>}; and
 * {@code [TOOL_RESULTS]..[/TOOL_RESULTS]} per tool result, in the order of the calls. Adjacent turns of one role
 * are merged, their texts joined by a blank line. Control tokens are separate {@link Segment}s, so text that spells
 * one is never a control token.
 *
 * <p>The model has three reasoning efforts: {@code none}, {@code off}, {@code minimal} and {@code low} map to
 * {@code low}, {@code medium} and {@code high} to {@code high} (the default), {@code xhigh} and {@code max} to
 * {@code max}.
 *
 * <p>An image of a user turn is {@code ([IMG] x width [IMG_BREAK]) x height} with the last break replaced by
 * {@code [IMG_END]}; only the {@code [IMG]} positions take image features. Images need the grid of each, from the
 * image processor.
 *
 * @author Haifeng Li
 */
public final class MistralChatEncoder {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * A piece of the prompt.
     *
     * @param text    the name of a control token, or message text.
     * @param control whether it is a control token.
     */
    public record Segment(String text, boolean control) { }

    /**
     * The effort level the model is told.
     *
     * @param options chat options; may be {@code null}.
     * @return {@code low}, {@code high} or {@code max}.
     */
    public static String effort(ChatOptions options) {
        if (options != null && "disabled".equals(options.thinkingMode())) {
            return "low";
        }
        String effort = options == null || options.reasoningEffort() == null ? "high" : options.reasoningEffort();
        return switch (effort) {
            case "none", "off", "minimal", "low" -> "low";
            case "xhigh", "max" -> "max";
            default -> "high";
        };
    }

    /**
     * Encodes a dialog to token ids.
     *
     * @param dialog  the conversation.
     * @param options chat options; may be {@code null}.
     * @param special the id of a control token.
     * @param text    the ids of message text.
     * @return the prompt ids.
     */
    public int[] encodeIds(List<Message> dialog, ChatOptions options,
                           ToIntFunction<String> special, Function<String, int[]> text) {
        return encodeIds(dialog, options, List.of(), special, text);
    }

    /**
     * Encodes a dialog with images to token ids.
     *
     * @param dialog  the conversation.
     * @param options chat options; may be {@code null}.
     * @param grids   the token grid {@code (width, height)} of every image, in order.
     * @param special the id of a control token.
     * @param text    the ids of message text.
     * @return the prompt ids.
     */
    public int[] encodeIds(List<Message> dialog, ChatOptions options, List<int[]> grids,
                           ToIntFunction<String> special, Function<String, int[]> text) {
        IntArrayList ids = new IntArrayList(1024);
        for (Segment s : encode(dialog, options, grids)) {
            if (s.control()) {
                ids.add(special.applyAsInt(s.text()));
            } else {
                for (int id : text.apply(s.text())) {
                    ids.add(id);
                }
            }
        }
        return ids.toArray();
    }

    /**
     * Encodes a dialog to segments.
     *
     * @param dialog  the conversation.
     * @param options chat options; may be {@code null}.
     * @return the prompt.
     */
    public List<Segment> encode(List<Message> dialog, ChatOptions options) {
        return encode(dialog, options, List.of());
    }

    /**
     * Encodes a dialog with images to segments.
     *
     * @param dialog  the conversation.
     * @param options chat options; may be {@code null}.
     * @param grids   the token grid {@code (width, height)} of every image of the dialog's user turns, in order.
     * @return the prompt.
     */
    public List<Segment> encode(List<Message> dialog, ChatOptions options, List<int[]> grids) {
        if (dialog == null || dialog.isEmpty()) {
            throw new IllegalArgumentException("No messages provided.");
        }
        ChatOptions opts = options == null ? ChatOptions.NONE : options;
        boolean dropHistoryReasoning = Boolean.FALSE.equals(opts.preserveThinking());
        int lastUser = -1;
        for (int i = 0; i < dialog.size(); i++) {
            if (dialog.get(i).role() == Role.user) {
                lastUser = i;
            }
        }

        List<Segment> out = new ArrayList<>();
        control(out, "<s>");
        boolean firstUser = true;
        List<String> callIds = new ArrayList<>();
        var images = grids.iterator();
        for (int from = 0, to; from < dialog.size(); from = to) {
            Role role = dialog.get(from).role();
            for (to = from + 1; to < dialog.size() && dialog.get(to).role() == role; to++) {
                // the run of turns of one role
            }
            List<Message> run = dialog.subList(from, to);
            switch (role) {
                case system -> {
                    for (Message m : run) {
                        wrap(out, "[SYSTEM_PROMPT]", text(m), "[/SYSTEM_PROMPT]");
                    }
                }
                case user -> {
                    if (firstUser) {
                        tools(out, opts.toolsForTemplate());
                        wrap(out, "[MODEL_SETTINGS]", PyJson.dumps(Map.of("reasoning_effort", effort(opts))),
                                "[/MODEL_SETTINGS]");
                        firstUser = false;
                    }
                    control(out, "[INST]");
                    for (Object chunk : chunks(run)) {
                        if (chunk instanceof String piece) {
                            plain(out, piece);
                        } else {
                            if (!images.hasNext()) {
                                throw new IllegalArgumentException("images are not supported here");
                            }
                            image(out, images.next());
                        }
                    }
                    control(out, "[/INST]");
                }
                case assistant -> callIds = assistant(out, run, !dropHistoryReasoning || from > lastUser);
                case tool -> results(out, run, callIds);
            }
        }
        if (images.hasNext()) {
            throw new IllegalArgumentException("more image grids than images");
        }
        return out;
    }

    /**
     * The texts and images of a run of user turns, as {@code mistral-common} merges them: texts that touch are one,
     * with a blank line between those of different messages; a lone text followed by a lone image changes places.
     * An image is the {@link ImageUrlPart} itself.
     */
    private static List<Object> chunks(List<Message> run) {
        List<Object> chunks = new ArrayList<>();
        StringBuilder pending = new StringBuilder();
        for (Message m : run) {
            boolean separate = !pending.isEmpty();
            for (ContentPart part : m.parts()) {
                if (part instanceof TextPart t) {
                    if (t.text().isEmpty()) {
                        continue;
                    }
                    if (separate && !pending.isEmpty()) {
                        pending.append("\n\n");
                        separate = false;
                    }
                    pending.append(t.text());
                } else if (part instanceof ImageUrlPart image) {
                    if (!pending.isEmpty()) {
                        chunks.add(pending.toString());
                        pending.setLength(0);
                    }
                    chunks.add(image);
                } else {
                    throw new IllegalArgumentException("audio and video are not supported");
                }
            }
        }
        if (!pending.isEmpty()) {
            chunks.add(pending.toString());
        }
        if (chunks.size() == 2 && chunks.get(0) instanceof String && chunks.get(1) instanceof ImageUrlPart) {
            java.util.Collections.swap(chunks, 0, 1);
        }
        return chunks;
    }

    private static void image(List<Segment> out, int[] grid) {
        for (int row = 0; row < grid[1]; row++) {
            for (int column = 0; column < grid[0]; column++) {
                control(out, "[IMG]");
            }
            control(out, row + 1 < grid[1] ? "[IMG_BREAK]" : "[IMG_END]");
        }
    }

    private static void control(List<Segment> out, String name) {
        out.add(new Segment(name, true));
    }

    private static void plain(List<Segment> out, String text) {
        if (!text.isEmpty()) {
            out.add(new Segment(text, false));
        }
    }

    private static void wrap(List<Segment> out, String open, String text, String close) {
        control(out, open);
        plain(out, text);
        control(out, close);
    }

    private static void append(StringBuilder joined, String text) {
        if (!text.isEmpty()) {
            if (!joined.isEmpty()) {
                joined.append("\n\n");
            }
            joined.append(text);
        }
    }

    private static String text(Message m) {
        StringBuilder sb = new StringBuilder();
        for (ContentPart part : m.parts()) {
            if (part instanceof TextPart t) {
                sb.append(t.text());
            } else {
                throw new IllegalArgumentException("only user messages may carry images");
            }
        }
        return sb.toString();
    }

    private static void tools(List<Segment> out, List<ToolDefinition> tools) {
        if (tools.isEmpty()) {
            return;
        }
        List<Object> list = new ArrayList<>(tools.size());
        for (ToolDefinition tool : tools) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", tool.function().name());
            function.put("description", tool.function().description() == null ? "" : tool.function().description());
            function.put("parameters", tool.function().parameters() == null ? Map.of() : tool.function().parameters());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("type", "function");
            entry.put("function", function);
            list.add(entry);
        }
        wrap(out, "[AVAILABLE_TOOLS]", PyJson.dumps(list), "[/AVAILABLE_TOOLS]");
    }

    /** One assistant turn from a run of assistant messages; returns the ids of its calls. */
    private static List<String> assistant(List<Segment> out, List<Message> run, boolean keepReasoning) {
        StringBuilder pending = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        int start = out.size();
        for (Message m : run) {
            String content = text(m);
            String reasoning = m.reasoning();
            int close = content.indexOf("</think>");
            if (reasoning == null && close >= 0) {
                // a reply echoed back as it was streamed: the reasoning, then the answer
                String head = content.substring(0, close);
                int open = head.indexOf("<think>");
                reasoning = open < 0 ? head : head.substring(open + "<think>".length());
                content = content.substring(close + "</think>".length());
            }
            if (keepReasoning && reasoning != null && !reasoning.isEmpty()) {
                plain(out, pending.toString());
                pending.setLength(0);
                wrap(out, "[THINK]", reasoning, "[/THINK]");
            }
            append(pending, content);
            if (m.toolCalls() != null) {
                calls.addAll(m.toolCalls());
            }
        }
        plain(out, pending.toString());
        if (out.size() == start && calls.isEmpty()) {
            throw new IllegalArgumentException("an assistant message needs content or tool calls");
        }
        List<String> ids = new ArrayList<>(calls.size());
        for (ToolCall call : calls) {
            control(out, "[TOOL_CALLS]");
            plain(out, call.function().name());
            control(out, "[ARGS]");
            plain(out, arguments(call.function().arguments()));
            ids.add(call.id());
        }
        control(out, "</s>");
        return ids;
    }

    /** The arguments re-serialized as Python does; text that is not JSON becomes a JSON string. */
    private static String arguments(String json) {
        if (json == null || json.isEmpty()) {
            return "{}";
        }
        try {
            return PyJson.dumps(MAPPER.readValue(json, Object.class));
        } catch (RuntimeException e) {
            return PyJson.dumps(json);
        }
    }

    /** The results of one turn's calls, in the order of the calls; results of unknown calls come last. */
    private static void results(List<Segment> out, List<Message> run, List<String> callIds) {
        List<Message> ordered = new ArrayList<>(run);
        ordered.sort(java.util.Comparator.comparingInt(m -> {
            int at = callIds.indexOf(m.toolCallId());
            return at < 0 ? Integer.MAX_VALUE : at;
        }));
        for (Message m : ordered) {
            wrap(out, "[TOOL_RESULTS]", text(m), "[/TOOL_RESULTS]");
        }
    }
}
