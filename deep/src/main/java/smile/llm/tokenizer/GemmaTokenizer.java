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
package smile.llm.tokenizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The tokenizer of Gemma models, loaded from the Hugging Face {@code tokenizer.json}.
 * <p>
 * It is a BPE over characters, not over bytes: the added tokens (such as
 * {@code <bos>}) are cut out of the text first, spaces become
 * {@code U+2581}, and every remaining piece is merged as one word. A character
 * that is not in the vocabulary becomes its UTF-8 bytes, as tokens
 * {@code <0x00>} to {@code <0xFF>}.
 * <p>
 * Added tokens written in the text are recognized, as in
 * {@code transformers}.
 *
 * @author Haifeng Li
 */
public class GemmaTokenizer implements Tokenizer {
    /** The character that stands for a space in the vocabulary. */
    private static final char SPACE = '\u2581';
    /** The token strings, by id. */
    private final String[] tokens;
    /** The ids of the token strings. */
    private final Map<String, Integer> vocab;
    /** The merge of a pair of ids, keyed by {@link #pair}. */
    private final Map<Long, Merge> merges;
    /** The added tokens, the longest first. */
    private final String[] added;
    /** The ids of the byte fallback tokens, by byte value. */
    private final int[] bytes = new int[256];
    /** The byte value of an id, or -1 if it is not a byte fallback token. */
    private final int[] byteValue;
    private final int longest;
    private final int bos;
    private final int eos;

    /** A merge rule: its priority (lower merges first) and the merged id. */
    private record Merge(int rank, int id) {
    }

    /** A merge candidate at a position of the word. */
    private record Candidate(int rank, int position, int left, int right, int id) implements Comparable<Candidate> {
        @Override
        public int compareTo(Candidate other) {
            return rank != other.rank ? Integer.compare(rank, other.rank) : Integer.compare(position, other.position);
        }
    }

    /**
     * Loads the tokenizer of a checkpoint.
     * @param path the {@code tokenizer.json} file.
     * @return the tokenizer.
     * @throws IOException if the file cannot be read or is not a Gemma BPE tokenizer.
     */
    public static GemmaTokenizer load(Path path) throws IOException {
        return new GemmaTokenizer(new ObjectMapper().readTree(path.toFile()));
    }

    private GemmaTokenizer(JsonNode root) throws IOException {
        JsonNode model = root.path("model");
        if (!"BPE".equals(model.path("type").asString("")) || !model.path("byte_fallback").asBoolean(false)) {
            throw new IOException("Not a Gemma tokenizer: expected a BPE model with byte fallback");
        }

        vocab = new HashMap<>(1 << 20);
        for (var entry : model.path("vocab").properties()) {
            vocab.put(entry.getKey(), entry.getValue().asInt());
        }

        var addedTokens = new ArrayList<String>();
        for (JsonNode token : root.path("added_tokens")) {
            String content = token.path("content").asString("");
            vocab.put(content, token.path("id").asInt());
            addedTokens.add(content);
        }
        addedTokens.sort((a, b) -> Integer.compare(b.length(), a.length()));
        added = addedTokens.toArray(String[]::new);

        int size = vocab.values().stream().mapToInt(Integer::intValue).max().orElse(-1) + 1;
        tokens = new String[size];
        vocab.forEach((token, id) -> tokens[id] = token);
        longest = vocab.keySet().stream().mapToInt(String::length).max().orElse(1);

        JsonNode rules = model.path("merges");
        merges = new HashMap<>(1 << 21);
        for (int rank = 0; rank < rules.size(); rank++) {
            JsonNode rule = rules.get(rank);
            // Either ["a", "b"] or "a b", depending on the version that saved the file.
            String[] parts = rule.isArray()
                    ? new String[] {rule.get(0).asString(), rule.get(1).asString()}
                    : rule.asString().split(" ", 2);
            Integer left = vocab.get(parts[0]);
            Integer right = vocab.get(parts[1]);
            Integer merged = vocab.get(parts[0] + parts[1]);
            if (left != null && right != null && merged != null) {
                merges.put(pair(left, right), new Merge(rank, merged));
            }
        }

        byteValue = new int[size];
        Arrays.fill(byteValue, -1);
        for (int b = 0; b < 256; b++) {
            bytes[b] = id(String.format("<0x%02X>", b));
            byteValue[bytes[b]] = b;
        }
        bos = id("<bos>");
        eos = id("<eos>");
    }

    private int id(String token) throws IOException {
        Integer id = vocab.get(token);
        if (id == null) {
            throw new IOException("Not a Gemma tokenizer: it has no token " + token);
        }
        return id;
    }

    private static long pair(int left, int right) {
        return ((long) left << 32) | right;
    }

    /**
     * Returns the number of token ids.
     * @return the vocabulary size.
     */
    public int size() {
        return tokens.length;
    }

    /**
     * Returns the length of the longest token, in characters: a text cannot
     * have fewer tokens than its length divided by it.
     * @return the length.
     */
    public int maxTokenLength() {
        return longest;
    }

    @Override
    public int[] encode(String text) {
        return encode(text, false, false);
    }

    @Override
    public int[] encode(String text, boolean bos, boolean eos) {
        var ids = new Ids(text.length() / 3 + 2);
        if (bos) ids.add(this.bos);

        int start = 0;
        for (int i = 0; i < text.length();) {
            String token = addedTokenAt(text, i);
            if (token == null) {
                i++;
            } else {
                word(text, start, i, ids);
                ids.add(vocab.get(token));
                i += token.length();
                start = i;
            }
        }
        word(text, start, text.length(), ids);

        if (eos) ids.add(this.eos);
        return Arrays.copyOf(ids.data, ids.size);
    }

    /** Returns the added token that starts at {@code i}, or null. */
    private String addedTokenAt(String text, int i) {
        char c = text.charAt(i);
        if (c != '<' && c != '[') return null;
        for (String token : added) {
            if (text.startsWith(token, i)) return token;
        }
        return null;
    }

    /** Appends the tokens of {@code text[start, end)}, which holds no added token. */
    private void word(String text, int start, int end, Ids out) {
        if (start == end) return;

        var symbols = new Ids(end - start);
        for (int i = start; i < end;) {
            int code = text.codePointAt(i);
            i += Character.charCount(code);
            String symbol = code == ' ' ? String.valueOf(SPACE) : Character.toString(code);
            Integer id = vocab.get(symbol);
            if (id != null) {
                symbols.add(id);
            } else {
                for (byte b : symbol.getBytes(StandardCharsets.UTF_8)) {
                    symbols.add(bytes[b & 0xFF]);
                }
            }
        }
        merge(symbols.data, symbols.size, out);
    }

    /**
     * Applies the merges in rank order, the leftmost first among equal ranks.
     * The symbols form a linked list, and the candidates a priority queue, so
     * that the time grows as n log n: a whole text is one word.
     */
    private void merge(int[] ids, int n, Ids out) {
        int[] previous = new int[n];
        int[] next = new int[n];
        for (int i = 0; i < n; i++) {
            previous[i] = i - 1;
            next[i] = i + 1;
        }

        var queue = new PriorityQueue<Candidate>();
        for (int i = 0; i + 1 < n; i++) {
            offer(queue, i, ids[i], ids[i + 1]);
        }

        while (!queue.isEmpty()) {
            Candidate candidate = queue.poll();
            int left = candidate.position;
            int right = next[left];
            // Skip a candidate whose symbols have changed since it was queued.
            if (ids[left] != candidate.left || right >= n || ids[right] != candidate.right) continue;

            ids[left] = candidate.id;
            ids[right] = -1;
            next[left] = next[right];
            if (next[left] < n) {
                previous[next[left]] = left;
                offer(queue, left, ids[left], ids[next[left]]);
            }
            if (previous[left] >= 0) {
                offer(queue, previous[left], ids[previous[left]], ids[left]);
            }
        }

        for (int i = 0; i < n; i = next[i]) {
            out.add(ids[i]);
        }
    }

    private void offer(PriorityQueue<Candidate> queue, int position, int left, int right) {
        Merge merge = merges.get(pair(left, right));
        if (merge != null) {
            queue.add(new Candidate(merge.rank, position, left, right, merge.id));
        }
    }

    @Override
    public String decode(int[] ids) {
        var text = new StringBuilder();
        var pending = new java.io.ByteArrayOutputStream();
        for (int id : ids) {
            if (id < 0 || id >= tokens.length || tokens[id] == null) continue;
            if (byteValue[id] >= 0) {
                pending.write(byteValue[id]);
            } else {
                flush(pending, text);
                text.append(tokens[id].replace(SPACE, ' '));
            }
        }
        flush(pending, text);
        return text.toString();
    }

    private static void flush(java.io.ByteArrayOutputStream pending, StringBuilder text) {
        if (pending.size() > 0) {
            text.append(pending.toString(StandardCharsets.UTF_8));
            pending.reset();
        }
    }

    @Override
    public String[] tokenize(String text) {
        List<String> list = new ArrayList<>();
        for (int id : encode(text)) {
            list.add(tokens[id]);
        }
        return list.toArray(String[]::new);
    }

    /** A growing array of ids. */
    private static class Ids {
        int[] data;
        int size;

        Ids(int capacity) {
            data = new int[Math.max(8, capacity)];
        }

        void add(int id) {
            if (size == data.length) data = Arrays.copyOf(data, size * 2);
            data[size++] = id;
        }
    }
}
