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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

public class GemmaTokenizerTest {
    /** A tokenizer with a few characters, the byte fallback tokens and some merges. */
    private static GemmaTokenizer tiny(Path dir) throws IOException {
        var vocab = new LinkedHashMap<String, Integer>();
        for (String token : new String[] {"<pad>", "<eos>", "<bos>", "a", "b", "\u2581", "aa", "ab", "\u2581a", "aab"}) {
            vocab.put(token, vocab.size());
        }
        for (int b = 0; b < 256; b++) {
            vocab.put(String.format("<0x%02X>", b), vocab.size());
        }
        var merges = new String[][] {{"a", "a"}, {"a", "b"}, {"\u2581", "a"}, {"aa", "b"}};
        var added = new Object[] {
                java.util.Map.of("id", 0, "content", "<pad>"),
                java.util.Map.of("id", 1, "content", "<eos>"),
                java.util.Map.of("id", 2, "content", "<bos>")};
        var json = java.util.Map.of("added_tokens", added,
                "model", java.util.Map.of("type", "BPE", "byte_fallback", true, "vocab", vocab, "merges", merges));
        Path file = dir.resolve("tokenizer.json");
        Files.writeString(file, new ObjectMapper().writeValueAsString(json));
        return GemmaTokenizer.load(file);
    }

    @Test
    public void testMergesByRankThenPosition(@TempDir Path dir) throws IOException {
        var tokenizer = tiny(dir);
        // "a a" merges before "a b", and the leftmost pair of equal rank first.
        assertArrayEquals(new String[] {"aab"}, tokenizer.tokenize("aab"));
        assertArrayEquals(new String[] {"aa", "a"}, tokenizer.tokenize("aaa"));
        // "a b" ranks before "space a".
        assertArrayEquals(new String[] {"\u2581", "ab"}, tokenizer.tokenize(" ab"));
    }

    @Test
    public void testSpecialTokensAndByteFallback(@TempDir Path dir) throws IOException {
        var tokenizer = tiny(dir);
        int[] ids = tokenizer.encode("a<eos> \u00e9", true, true);
        assertArrayEquals(new String[] {"a", "<eos>", "\u2581", "<0xC3>", "<0xA9>"},
                tokenizer.tokenize("a<eos> \u00e9"));
        assertEquals(2, ids[0]);
        assertEquals(1, ids[ids.length - 1]);
        assertEquals("<bos>a<eos> \u00e9<eos>", tokenizer.decode(ids));
        assertEquals(0, tokenizer.encode("").length);
        assertArrayEquals(new int[] {2, 1}, tokenizer.encode("", true, true));
    }

    @Test
    public void testRejectsOtherTokenizers(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("tokenizer.json");
        Files.writeString(file, "{\"model\":{\"type\":\"WordPiece\"}}");
        assertThrows(IOException.class, () -> GemmaTokenizer.load(file));
    }
}
