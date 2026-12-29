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

/**
 * Separates the reasoning from the answer in the text a model streams when its prompt ended inside an open reasoning block: the
 * text up to {@code </think>} is reasoning, the text after it (without the whitespace that follows the tag) is the answer. The
 * closing tag is cut from the output, also when it is split between two chunks.
 *
 * @author Haifeng Li
 */
final class StreamingReasoningSplitter {
    /** A piece of the stream. */
    record Piece(boolean reasoning, String text) { }

    private static final String END = "</think>";
    private static final String BEGIN = "<think>";
    private boolean reasoning;
    private boolean answerStarted;
    private String held = "";
    /** Still waiting to see whether the reply opens a reasoning block itself. */
    private boolean opening;

    /**
     * Creates a splitter.
     *
     * @param startsInReasoning whether the text starts inside the reasoning block.
     */
    StreamingReasoningSplitter(boolean startsInReasoning) {
        this.reasoning = startsInReasoning;
        this.answerStarted = !startsInReasoning;
    }

    /**
     * Creates a splitter for a model that may or may not open its reply with {@code <think>}: with the tag, the reply
     * starts in reasoning (and the tag is cut); without it, everything is the answer.
     *
     * @return the splitter.
     */
    static StreamingReasoningSplitter mayOpenReasoning() {
        var splitter = new StreamingReasoningSplitter(false);
        splitter.opening = true;
        return splitter;
    }

    /**
     * Takes the next chunk of text.
     *
     * @param chunk the text.
     * @return the pieces it completes, in order (possibly none: a possible start of the closing tag is held back).
     */
    List<Piece> push(String chunk) {
        List<Piece> out = new ArrayList<>(2);
        String text = held + chunk;
        held = "";
        if (opening) {
            if (text.length() < BEGIN.length() && BEGIN.startsWith(text)) {
                held = text;
                return out;
            }
            opening = false;
            if (text.startsWith(BEGIN)) {
                reasoning = true;
                answerStarted = false;
                text = text.substring(BEGIN.length());
            }
        }
        if (reasoning) {
            int i = text.indexOf(END);
            if (i < 0) {
                int keep = 0;
                for (int n = Math.min(END.length() - 1, text.length()); n > 0; n--) {
                    if (text.endsWith(END.substring(0, n))) {
                        keep = n;
                        break;
                    }
                }
                held = text.substring(text.length() - keep);
                text = text.substring(0, text.length() - keep);
                if (!text.isEmpty()) {
                    out.add(new Piece(true, text));
                }
                return out;
            }
            if (i > 0) {
                out.add(new Piece(true, text.substring(0, i)));
            }
            reasoning = false;
            text = text.substring(i + END.length());
        }
        if (!answerStarted) {
            text = text.stripLeading();
            if (text.isEmpty()) {
                return out;
            }
            answerStarted = true;
        }
        if (!text.isEmpty()) {
            out.add(new Piece(false, text));
        }
        return out;
    }

    /**
     * Ends the stream.
     *
     * @return what was held back (reasoning that ended in a partial closing tag).
     */
    List<Piece> finish() {
        List<Piece> out = new ArrayList<>(1);
        if ((reasoning || opening) && !held.isEmpty()) {
            out.add(new Piece(reasoning, held));
        }
        held = "";
        return out;
    }
}
