/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.asr.model.whisper;

import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Turns tokens into pieces of text as they arrive. A token may end inside a
 * character, whose bytes the next token completes.
 *
 * @author Haifeng Li
 */
class TextStream implements IntConsumer {
    private final WhisperTokenizer tokenizer;
    private final Consumer<String> listener;
    private int[] tokens = new int[64];
    private int length;
    /** The characters of the current tokens that have been sent. */
    private int sent;
    /** Whether anything has been sent, as the text starts without white space. */
    private boolean started;

    TextStream(WhisperTokenizer tokenizer, Consumer<String> listener) {
        this.tokenizer = tokenizer;
        this.listener = listener;
    }

    @Override
    public void accept(int token) {
        if (length == tokens.length) {
            tokens = Arrays.copyOf(tokens, 2 * length);
        }
        tokens[length++] = token;
        String text = tokenizer.decode(Arrays.copyOf(tokens, length));
        // U+FFFD at the end stands for a character that is not complete yet.
        if (!text.endsWith("\uFFFD")) {
            send(text);
        }
    }

    /** Sends what is left and starts over, at the end of a window. */
    void flush() {
        send(tokenizer.decode(Arrays.copyOf(tokens, length)));
        length = 0;
        sent = 0;
    }

    private void send(String text) {
        if (text.length() <= sent) return;
        String piece = text.substring(sent);
        sent = text.length();
        if (!started) {
            piece = piece.stripLeading();
        }
        if (!piece.isEmpty()) {
            started = true;
            listener.accept(piece);
        }
    }
}
