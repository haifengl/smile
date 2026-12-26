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
package smile.rerank.model.qwen;

import java.io.IOException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import smile.llm.model.qwen.Tokenizer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Makes the tokens of a read: a fixed judge prompt around the instruction, the
 * query and one document. Text of the request cannot make a control token.
 *
 * @author Haifeng Li
 */
class RerankPrompt {
    /** The instruction of a request that names none. */
    static final String INSTRUCTION = "Given a web search query, retrieve relevant passages that answer the query";
    /** What comes before the request. */
    private static final String PREFIX = "<|im_start|>system\nJudge whether the Document meets the requirements "
            + "based on the Query and the Instruct provided. Note that the answer can only be \"yes\" or \"no\"."
            + "<|im_end|>\n<|im_start|>user\n";
    /** What comes after the request, up to the token that answers. */
    private static final String SUFFIX = "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n";
    /** A generous number of characters per token, to cut a huge text before it is tokenized. */
    private static final int CHARACTERS_PER_TOKEN = 32;

    private final Tokenizer tokenizer;
    private final int[] prefix;
    private final int[] suffix;

    private RerankPrompt(Tokenizer tokenizer, int[] prefix, int[] suffix) {
        this.tokenizer = tokenizer;
        this.prefix = prefix;
        this.suffix = suffix;
    }

    static RerankPrompt load(Path directory) throws IOException {
        Tokenizer tokenizer = Tokenizer.of(directory.toString());
        int[] prefix = tokenizer.encodeWithSpecials(PREFIX);
        int[] suffix = tokenizer.encodeWithSpecials(SUFFIX);
        // From here on only the added tokens that are not special stay whole, as in the reference
        // tokenizer with split_special_tokens.
        List<String> plain = new ArrayList<>();
        JsonNode root = new ObjectMapper().readTree(directory.resolve("tokenizer.json").toFile());
        for (JsonNode token : root.path("added_tokens")) {
            if (!token.path("special").asBoolean()) {
                plain.add(token.path("content").asString());
            }
        }
        tokenizer.registerAtomicTokens(plain);
        return new RerankPrompt(tokenizer, prefix, suffix);
    }

    private int[] encode(String text) {
        return tokenizer.encodeWithSpecials(Normalizer.normalize(text, Normalizer.Form.NFC));
    }

    private static String clip(String text, int tokens) {
        long characters = (long) tokens * CHARACTERS_PER_TOKEN;
        return text.length() <= characters ? text : text.substring(0, (int) characters);
    }

    /**
     * Returns the tokens of one read for each document.
     *
     * @param instruction the instruction, or {@code null}.
     * @param maxDocumentTokens the token limit of a document, or 0.
     * @param maxTokens the token limit of a read.
     */
    List<int[]> reads(String instruction, String query, List<String> documents,
                      int maxDocumentTokens, int maxTokens) {
        String head = "<Instruct>: " + (instruction == null ? INSTRUCTION : instruction)
                + "\n<Query>: " + query + "\n<Document>: ";
        int room = maxTokens - prefix.length - suffix.length;
        if (head.length() > (long) maxTokens * CHARACTERS_PER_TOKEN || encode(head).length >= room) {
            throw new IllegalArgumentException("The query and instruction leave no room for a document within "
                    + maxTokens + " tokens");
        }
        int documentLimit = maxDocumentTokens > 0 ? Math.min(maxDocumentTokens, room) : room;
        List<int[]> reads = new ArrayList<>(documents.size());
        for (String document : documents) {
            document = clip(document, documentLimit);
            if (maxDocumentTokens > 0) {
                int[] ids = encode(document);
                if (ids.length > maxDocumentTokens) {
                    document = tokenizer.decode(Arrays.copyOf(ids, maxDocumentTokens));
                }
            }
            int[] body = encode(head + document);
            int length = Math.min(body.length, room);
            int[] read = Arrays.copyOf(prefix, prefix.length + length + suffix.length);
            System.arraycopy(body, 0, read, prefix.length, length);
            System.arraycopy(suffix, 0, read, prefix.length + length, suffix.length);
            reads.add(read);
        }
        return reads;
    }
}
