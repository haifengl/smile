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
package smile.serve.chat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StreamingReasoningSplitterTest {
    private static String[] run(boolean reasoning, String... chunks) {
        var s = new StreamingReasoningSplitter(reasoning);
        StringBuilder r = new StringBuilder(), a = new StringBuilder();
        List<StreamingReasoningSplitter.Piece> all = new ArrayList<>();
        for (String c : chunks) {
            all.addAll(s.push(c));
        }
        all.addAll(s.finish());
        for (var p : all) {
            (p.reasoning() ? r : a).append(p.text());
        }
        return new String[]{r.toString(), a.toString()};
    }

    @Test
    void closingTagInsideAChunk() {
        assertEquals("[think so, done]", "[" + String.join("|", run(true, "think so", ", done</think>", "\n\n391 it is")[0]) + "]");
        assertEquals("391 it is", run(true, "think so", ", done</think>", "\n\n391 it is")[1]);
    }

    @Test
    void closingTagWithTheAnswerInTheSameChunk() {
        String[] r = run(true, "a ", "b</think>\n\nanswer");
        assertEquals("a b", r[0]);
        assertEquals("answer", r[1]);
    }

    @Test
    void closingTagSplitBetweenChunks() {
        String[] r = run(true, "reason</th", "ink>", " answer");
        assertEquals("reason", r[0]);
        assertEquals("answer", r[1]);
    }

    @Test
    void almostATagIsReasoning() {
        String[] r = run(true, "x </thi", "nk x");
        assertEquals("x </think x", r[0]);
        assertEquals("", r[1]);
    }

    @Test
    void noReasoningBlock() {
        String[] r = run(false, "Paris", " is it");
        assertEquals("", r[0]);
        assertEquals("Paris is it", r[1]);
    }

    @Test
    void streamEndsInsideTheReasoning() {
        String[] r = run(true, "still thinking</th");
        assertEquals("still thinking</th", r[0]);
        assertEquals("", r[1]);
    }

    private static String join(java.util.List<StreamingReasoningSplitter.Piece> pieces, boolean reasoning) {
        return pieces.stream().filter(x -> x.reasoning() == reasoning).map(StreamingReasoningSplitter.Piece::text)
                .collect(java.util.stream.Collectors.joining());
    }

    @org.junit.jupiter.api.Test
    public void testGivenReplyOpensReasoningWhenSplitThenTagsAreCut() {
        var splitter = StreamingReasoningSplitter.mayOpenReasoning();
        var pieces = new java.util.ArrayList<StreamingReasoningSplitter.Piece>();
        for (String chunk : new String[]{"<th", "ink>because", "</thi", "nk>\n\nParis"}) {
            pieces.addAll(splitter.push(chunk));
        }
        pieces.addAll(splitter.finish());
        org.junit.jupiter.api.Assertions.assertEquals("because", join(pieces, true));
        org.junit.jupiter.api.Assertions.assertEquals("Paris", join(pieces, false));
    }

    @org.junit.jupiter.api.Test
    public void testGivenReplyWithoutOpenerWhenSplitThenAllIsAnswer() {
        var splitter = StreamingReasoningSplitter.mayOpenReasoning();
        var pieces = new java.util.ArrayList<>(splitter.push("<t"));
        pieces.addAll(splitter.push("able> is HTML"));
        pieces.addAll(splitter.finish());
        org.junit.jupiter.api.Assertions.assertEquals("<table> is HTML", join(pieces, false));
        org.junit.jupiter.api.Assertions.assertEquals("", join(pieces, true));
    }
}
