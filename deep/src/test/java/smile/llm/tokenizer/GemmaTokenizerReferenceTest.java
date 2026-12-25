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
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares token ids with those of transformers. Needs {@code model/embedding}
 * as written by {@code deep/tools/embeddinggemma_reference.py}.
 */
@Tag("integration")
public class GemmaTokenizerReferenceTest {
    @Test
    public void testMatchesTransformers() throws IOException {
        Path root = Path.of("model/embedding");
        Path references = root.resolve("reference/tokens.jsonl");
        Assumptions.assumeTrue(Files.isRegularFile(references), "model/embedding/reference is not found");
        var tokenizer = GemmaTokenizer.load(root.resolve("embeddinggemma-2/tokenizer.json"));
        var mapper = new ObjectMapper();

        int cases = 0;
        int different = 0;
        String first = null;
        for (String line : Files.readAllLines(references, StandardCharsets.UTF_8)) {
            JsonNode c = mapper.readTree(line);
            String text = c.get("text").asString();
            int[] expected = new int[c.get("ids").size()];
            for (int i = 0; i < expected.length; i++) {
                expected[i] = c.get("ids").get(i).asInt();
            }
            cases++;
            if (!java.util.Arrays.equals(expected, tokenizer.encode(text, true, true))) {
                different++;
                if (first == null) first = text;
            }
        }
        assertTrue(cases > 1000, "too few cases: " + cases);
        assertEquals(0, different, different + " of " + cases + " texts differ, the first: " + first);
        System.out.println("Gemma tokenizer: " + cases + " texts have the ids of transformers");
    }
}
