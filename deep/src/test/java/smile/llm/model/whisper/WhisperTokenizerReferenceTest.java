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
package smile.llm.model.whisper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.llm.model.whisper.WhisperGenerationConfig.Task;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compares token ids with those of transformers. Needs {@code model/whisper} as
 * written by {@code deep/tools/whisper_reference.py}.
 */
@Tag("integration")
public class WhisperTokenizerReferenceTest {
    private static int[] ids(JsonNode array) {
        int[] ids = new int[array.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = array.get(i).asInt();
        }
        return ids;
    }

    @Test
    public void testMatchesTransformers() throws IOException {
        Path root = Path.of("model/whisper");
        Assumptions.assumeTrue(Files.isRegularFile(root.resolve("reference/tokenizer.json")),
                "model/whisper/reference is not found");
        var tokenizer = WhisperTokenizer.load(root.resolve("large-v3/tokenizer.json"));
        var config = WhisperGenerationConfig.load(root.resolve("large-v3/generation_config.json"));
        var mapper = new ObjectMapper();
        JsonNode references = mapper.readTree(root.resolve("reference/tokenizer.json").toFile());

        assertEquals(tokenizer.id("<|endoftext|>"), config.endOfText());
        assertEquals(tokenizer.id("<|startoftranscript|>"), config.startOfTranscript());

        int cases = 0;
        for (JsonNode c : references.get("cases")) {
            String text = c.get("text").asString();
            assertArrayEquals(ids(c.get("ids")), tokenizer.encode(text), text);
            assertEquals(text, tokenizer.decode(ids(c.get("ids"))));
            cases++;
        }
        for (JsonNode p : references.get("prompts")) {
            assertArrayEquals(ids(p.get("ids")),
                    tokenizer.prompt(p.get("text").asString(), config.maxPromptTokens()), p.get("text").asString());
        }
        assertTrue(cases > 10 && references.get("prompts").size() > 2);

        for (JsonNode clip : mapper.readTree(root.resolve("reference/index.json").toFile())) {
            assertArrayEquals(ids(clip.get("prompt_ids")),
                    config.startTokens(clip.get("language").asString(), Task.TRANSCRIBE, false, new int[0]));
            for (String mode : new String[] {"timestamps", "plain"}) {
                if (clip.has(mode)) {
                    assertEquals(clip.get(mode).get("text").asString(),
                            tokenizer.decode(ids(clip.get(mode).get("ids"))), clip.get("name").asString());
                }
            }
        }
    }
}
