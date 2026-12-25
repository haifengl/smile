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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import smile.llm.tokenizer.Gpt2ByteMap;
import smile.llm.tokenizer.Tiktoken;
import smile.util.Bytes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The tokenizer of Whisper: the byte-level BPE of GPT-2 for text, followed by
 * special tokens for the languages and tasks and by one token for every 20 ms of
 * timestamp.
 * <p>
 * Text is never encoded into special tokens, so a user's prompt cannot inject
 * control tokens.
 *
 * @author Haifeng Li
 */
public class WhisperTokenizer {
    /** The seconds between two timestamp tokens. */
    public static final double TIMESTAMP_STEP = 0.02;
    private static final Pattern PATTERN = Pattern.compile(
            "'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final String END_OF_TEXT = "<|endoftext|>";

    private final Tiktoken bpe;
    private final Map<String, Integer> special;
    private final int endOfText;
    private final int firstTimestamp;

    private WhisperTokenizer(Map<Bytes, Integer> ranks, Map<String, Integer> special) {
        this.special = Map.copyOf(special);
        // With no other special token, Tiktoken gives this one the id after the vocabulary.
        this.bpe = new Tiktoken(PATTERN, ranks, END_OF_TEXT, END_OF_TEXT, END_OF_TEXT);
        this.endOfText = id(END_OF_TEXT);
        if (endOfText != ranks.size()) {
            throw new IllegalArgumentException("Special tokens must follow the vocabulary");
        }
        this.firstTimestamp = id("<|0.00|>");
    }

    /**
     * Loads a tokenizer.
     *
     * @param tokenizerJson the {@code tokenizer.json} of the checkpoint.
     * @return the tokenizer.
     * @throws IOException if the file cannot be read.
     */
    public static WhisperTokenizer load(Path tokenizerJson) throws IOException {
        JsonNode root = new ObjectMapper().readTree(tokenizerJson.toFile());
        JsonNode vocab = root.path("model").path("vocab");
        JsonNode added = root.path("added_tokens");
        if (!vocab.isObject() || !added.isArray()) {
            throw new IOException("Not a Whisper tokenizer: " + tokenizerJson);
        }
        Map<Bytes, Integer> ranks = new HashMap<>();
        vocab.properties().forEach(e -> ranks.put(Gpt2ByteMap.vocabTokenToBytes(e.getKey()), e.getValue().asInt()));
        Map<String, Integer> special = new HashMap<>();
        for (JsonNode token : added) {
            special.put(token.path("content").asString(), token.path("id").asInt());
        }
        return new WhisperTokenizer(ranks, special);
    }

    /**
     * Returns the id of a special token.
     *
     * @param token the token, such as {@code "<|startoftranscript|>"}.
     * @return its id.
     * @throws IllegalArgumentException if the tokenizer has no such token.
     */
    public int id(String token) {
        Integer id = special.get(token);
        if (id == null) {
            throw new IllegalArgumentException("Unknown special token: " + token);
        }
        return id;
    }

    /**
     * Encodes text. Nothing in it becomes a special token.
     *
     * @param text the text.
     * @return the token ids.
     */
    public int[] encode(String text) {
        return bpe.encode(text);
    }

    /**
     * Decodes the text of a transcription. Special tokens and timestamps are left out.
     *
     * @param tokens the token ids.
     * @return the text.
     */
    public String decode(int[] tokens) {
        return bpe.decode(Arrays.stream(tokens).filter(t -> t >= 0 && t < endOfText).toArray());
    }

    /**
     * Returns the tokens that tell the decoder what was said before, or which
     * words to expect. Only the last {@code limit} tokens of the prompt are kept.
     *
     * @param prompt the text.
     * @param limit the largest number of tokens of the text.
     * @return {@code <|startofprev|>} followed by the tokens of the text, empty for a blank prompt.
     */
    public int[] prompt(String prompt, int limit) {
        if (prompt == null || prompt.isBlank()) {
            return new int[0];
        }
        int[] text = encode(" " + prompt.strip());
        int keep = Math.min(limit, text.length);
        int[] tokens = new int[keep + 1];
        tokens[0] = id("<|startofprev|>");
        System.arraycopy(text, text.length - keep, tokens, 1, keep);
        return tokens;
    }

    /**
     * Returns whether a token is a timestamp.
     *
     * @param token the token id.
     * @return true for a timestamp.
     */
    public boolean isTimestamp(int token) {
        return token >= firstTimestamp;
    }

    /**
     * Returns the time of a timestamp token from the start of the window.
     *
     * @param token a timestamp token.
     * @return the time in seconds.
     */
    public double seconds(int token) {
        if (!isTimestamp(token)) {
            throw new IllegalArgumentException("Not a timestamp: " + token);
        }
        return (token - firstTimestamp) * TIMESTAMP_STEP;
    }
}
