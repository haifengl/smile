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
package smile.llm.model.mistral;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import smile.llm.tokenizer.Tiktoken;
import smile.llm.tokenizer.Tokenizer;
import smile.util.Bytes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The Tekken tokenizer ({@code tekken.json}): byte-level BPE in which the ids {@code 0..999} are special tokens and
 * the vocabulary follows them. Text never encodes to a special token, so a message that spells {@code [INST]} stays
 * text; the chat encoder places the control tokens by id ({@link #specialId}).
 *
 * <p>Decoding renders {@code [THINK]} and {@code [/THINK]} as {@code <think>} and {@code </think>}, keeps the two
 * tool-call markers, and drops the other special tokens when asked to skip them.
 *
 * @author Haifeng Li
 */
public final class Mistral5Tokenizer implements Tokenizer {
    /** Beginning of a sequence. */
    public static final String BOS = "<s>";
    /** End of a turn. */
    public static final String EOS = "</s>";

    /** The BPE over the vocabulary; its own special tokens are placeholders that no text spells. */
    private static final class Bpe extends Tiktoken {
        Bpe(Pattern pattern, Map<Bytes, Integer> ranks) {
            super(pattern, ranks, "\u0000bos\u0000", "\u0000eos\u0000", "\u0000bos\u0000", "\u0000eos\u0000");
        }
    }

    private final Bpe bpe;
    private final Map<String, Integer> specials = new HashMap<>();
    private final String[] specialNames;
    private final boolean[] control;
    private final byte[][] pieces;
    private final int bos;
    private final int eos;
    private final int pad;

    private Mistral5Tokenizer(JsonNode tekken) {
        JsonNode config = tekken.get("config");
        int specialCount = config.get("default_num_special_tokens").asInt();
        int size = config.get("default_vocab_size").asInt();
        specialNames = new String[specialCount];
        control = new boolean[specialCount];
        for (JsonNode token : tekken.get("special_tokens")) {
            int id = token.get("rank").asInt();
            specialNames[id] = token.get("token_str").asString();
            control[id] = token.get("is_control").asBoolean();
            specials.put(specialNames[id], id);
        }
        pieces = new byte[size][];
        Map<Bytes, Integer> ranks = new HashMap<>(2 * size);
        for (JsonNode token : tekken.get("vocab")) {
            int id = specialCount + token.get("rank").asInt();
            if (id < size) {
                pieces[id] = Base64.getDecoder().decode(token.get("token_bytes").asString());
                ranks.put(new Bytes(pieces[id]), id);
            }
        }
        this.bpe = new Bpe(Pattern.compile(config.get("pattern").asString(), Pattern.UNICODE_CHARACTER_CLASS), ranks);
        this.bos = specialId(BOS);
        this.eos = specialId(EOS);
        this.pad = specialId("<pad>");
    }

    /**
     * Loads {@code tekken.json}.
     *
     * @param dir the checkpoint directory.
     * @return the tokenizer.
     * @throws IOException if the file cannot be read.
     */
    public static Mistral5Tokenizer of(Path dir) throws IOException {
        return new Mistral5Tokenizer(new ObjectMapper().readTree(dir.resolve("tekken.json").toFile()));
    }

    /**
     * The id of a special token.
     *
     * @param name the token, such as {@code [INST]}.
     * @return its id.
     * @throws IllegalArgumentException if there is no such token.
     */
    public int specialId(String name) {
        Integer id = specials.get(name);
        if (id == null) {
            throw new IllegalArgumentException("no special token " + name);
        }
        return id;
    }

    /** The padding token id. */
    public int pad() {
        return pad;
    }

    /** The token ids that end a reply. */
    public int[] stopTokens() {
        return new int[]{eos};
    }

    @Override
    public int[] encode(String text) {
        return bpe.encode(text);
    }

    @Override
    public int[] encode(String text, boolean addBos, boolean addEos) {
        int[] ids = bpe.encode(text);
        if (!addBos && !addEos) {
            return ids;
        }
        int[] out = new int[ids.length + (addBos ? 1 : 0) + (addEos ? 1 : 0)];
        System.arraycopy(ids, 0, out, addBos ? 1 : 0, ids.length);
        if (addBos) {
            out[0] = bos;
        }
        if (addEos) {
            out[out.length - 1] = eos;
        }
        return out;
    }

    @Override
    public String[] tokenize(String text) {
        return bpe.tokenize(text);
    }

    private byte[] bytes(int id, boolean skipSpecial) {
        if (id >= 0 && id < specialNames.length) {
            String name = specialNames[id];
            String shown = switch (name) {
                case "[THINK]" -> "<think>";
                case "[/THINK]" -> "</think>";
                case "[TOOL_CALLS]", "[ARGS]" -> name;
                default -> skipSpecial && control[id] ? "" : name;
            };
            return shown.getBytes(StandardCharsets.UTF_8);
        }
        return id >= 0 && id < pieces.length && pieces[id] != null ? pieces[id] : new byte[0];
    }

    private ByteBuffer concat(int[] tokens, boolean skipSpecial) {
        var out = new java.io.ByteArrayOutputStream();
        for (int id : tokens) {
            out.writeBytes(bytes(id, skipSpecial));
        }
        return ByteBuffer.wrap(out.toByteArray());
    }

    @Override
    public String decode(int[] tokens) {
        return StandardCharsets.UTF_8.decode(concat(tokens, false)).toString();
    }

    @Override
    public String tryDecode(int[] tokens, boolean skipSpecial) throws CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(concat(tokens, skipSpecial)).toString();
    }
}
