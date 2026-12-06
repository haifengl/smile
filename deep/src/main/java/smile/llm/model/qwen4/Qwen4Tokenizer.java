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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import smile.llm.ChatOptions;
import smile.llm.Message;
import smile.llm.model.qwen.Tokenizer;
import smile.llm.template.Qwen4ChatEncoder;

/**
 * The Qwen4 tokenizer: the Qwen3.5 byte-level BPE vocabulary (the checkpoint ships it as {@code tiktoken.model} and, for
 * compatibility, as {@code tokenizer-compat/tokenizer.json}, which gives the same ids) with the Qwen4 chat encoding of
 * {@link Qwen4ChatEncoder}: protocol delimiters are control tokens, all message data is tokenized as plain text.
 *
 * @author Haifeng Li
 */
public final class Qwen4Tokenizer {
    /** The end-of-turn token. */
    public static final String IM_END = "<|im_end|>";
    /** The end-of-text token (also the padding token). */
    public static final String END_OF_TEXT = "<|endoftext|>";

    private final Tokenizer tokenizer;
    private final Qwen4ChatEncoder encoder = new Qwen4ChatEncoder();

    private Qwen4Tokenizer(Tokenizer tokenizer) {
        this.tokenizer = tokenizer;
    }

    /**
     * Loads the tokenizer of a checkpoint directory ({@code tokenizer-compat/tokenizer.json}, else {@code tokenizer.json}).
     *
     * @param checkpointDir the model directory.
     * @return the tokenizer.
     * @throws IOException if no tokenizer files are found.
     */
    public static Qwen4Tokenizer of(String checkpointDir) throws IOException {
        Path dir = Path.of(checkpointDir);
        Path compat = dir.resolve("tokenizer-compat");
        if (Files.exists(compat.resolve("tokenizer.json"))) {
            dir = compat;
        }
        return new Qwen4Tokenizer(Tokenizer.of(dir.toString()));
    }

    /**
     * Tokenizes one segment of the conversation.
     *
     * @param text         the text.
     * @param allowSpecial whether control-token strings stand for control tokens (protocol scaffolding) or are plain text.
     * @return token ids.
     */
    public int[] tokenizeSegment(String text, boolean allowSpecial) {
        return allowSpecial ? tokenizer.encodeWithSpecials(text) : tokenizer.encode(text, false, false);
    }

    /**
     * Encodes a conversation with the generation prompt.
     *
     * @param dialog  the messages.
     * @param options chat options (tools, thinking mode, reasoning effort, preserve thinking); may be {@code null}.
     * @return the prompt ids.
     */
    public int[] encodeDialog(List<Message> dialog, ChatOptions options) {
        return encoder.encodeIds(dialog, options, true, this::tokenizeSegment);
    }

    /**
     * Encodes plain text.
     *
     * @param text the text.
     * @return token ids.
     */
    public int[] encode(String text) {
        return tokenizer.encode(text, false, false);
    }

    /**
     * Decodes token ids.
     *
     * @param tokens the ids.
     * @return the text.
     */
    public String decode(int[] tokens) {
        return tokenizer.decode(tokens);
    }

    /**
     * The tokens that end a generation.
     *
     * @return the ids of {@code <|im_end|>} and {@code <|endoftext|>}.
     */
    public int[] stopTokens() {
        return new int[]{tokenizer.encodeWithSpecials(IM_END)[0], tokenizer.encodeWithSpecials(END_OF_TEXT)[0]};
    }

    /**
     * The padding token.
     *
     * @return the id of {@code <|endoftext|>}.
     */
    public int pad() {
        return tokenizer.encodeWithSpecials(END_OF_TEXT)[0];
    }

    /**
     * The underlying tokenizer.
     *
     * @return the Qwen tokenizer.
     */
    public Tokenizer base() {
        return tokenizer;
    }
}
