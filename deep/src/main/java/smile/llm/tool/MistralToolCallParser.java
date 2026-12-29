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

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import smile.llm.FinishReason;
import smile.llm.FunctionCall;
import smile.llm.ToolCall;

/**
 * Parses Mistral tool calls, {@code [TOOL_CALLS]name[ARGS]{..}} once per call, from the decoded reply. The reasoning
 * before {@code </think>} is dropped. A call cut off by the token limit is kept with the arguments read so far.
 *
 * @author Haifeng Li
 */
public final class MistralToolCallParser implements ToolCallParser {
    private static final String CALLS = "[TOOL_CALLS]";
    private static final String ARGS = "[ARGS]";
    private static final String ID_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    @Override
    public ParseResult parse(String assistantText) {
        if (assistantText == null) {
            return new ParseResult("", List.of(), FinishReason.stop);
        }
        int close = assistantText.lastIndexOf("</think>");
        String text = close < 0 ? assistantText : assistantText.substring(close + "</think>".length());
        int first = text.indexOf(CALLS);
        if (first < 0) {
            return new ParseResult(text.strip(), List.of(), FinishReason.stop);
        }
        List<ToolCall> calls = new ArrayList<>();
        for (int at = first; at >= 0; ) {
            int next = text.indexOf(CALLS, at + CALLS.length());
            String body = text.substring(at + CALLS.length(), next < 0 ? text.length() : next);
            int args = body.indexOf(ARGS);
            if (args > 0) {
                // a mistral id is 9 letters or digits
                StringBuilder id = new StringBuilder(9);
                for (int i = 0; i < 9; i++) {
                    id.append(ID_CHARS.charAt(RANDOM.nextInt(ID_CHARS.length())));
                }
                calls.add(ToolCall.function(id.toString(), new FunctionCall(
                        body.substring(0, args).strip(), body.substring(args + ARGS.length()).strip())));
            }
            at = next;
        }
        if (calls.isEmpty()) {
            return new ParseResult(text.strip(), List.of(), FinishReason.stop);
        }
        String prefix = text.substring(0, first).strip();
        return new ParseResult(prefix.isEmpty() ? null : prefix, calls, FinishReason.tool_calls);
    }
}
