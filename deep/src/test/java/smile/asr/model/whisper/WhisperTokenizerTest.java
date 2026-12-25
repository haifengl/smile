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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import smile.asr.Transcription;
import smile.llm.tokenizer.Gpt2ByteMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.asr.model.whisper.WhisperGenerationConfig.Task;
import static org.junit.jupiter.api.Assertions.*;

/** Tests on a tiny vocabulary: the 256 bytes and the merge "he". */
public class WhisperTokenizerTest {
    @TempDir
    static Path dir;
    static WhisperTokenizer tokenizer;
    static WhisperGenerationConfig config;

    @BeforeAll
    static void load() throws IOException {
        List<String> vocab = new ArrayList<>();
        for (int b = 0; b < 256; b++) {
            vocab.add("\"" + escape(String.valueOf(Gpt2ByteMap.byteToUnicode(b))) + "\":" + b);
        }
        vocab.add("\"he\":256");
        String[] names = {"<|endoftext|>", "<|startoftranscript|>", "<|en|>", "<|fr|>", "<|translate|>",
                "<|transcribe|>", "<|startofprev|>", "<|notimestamps|>", "<|0.00|>", "<|0.02|>"};
        List<String> added = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            added.add("{\"id\":" + (257 + i) + ",\"content\":\"" + names[i] + "\"}");
        }
        Files.writeString(dir.resolve("tokenizer.json"), "{\"model\":{\"vocab\":{" + String.join(",", vocab)
                + "}},\"added_tokens\":[" + String.join(",", added) + "]}");
        Files.writeString(dir.resolve("generation_config.json"), """
                {"decoder_start_token_id": 258, "eos_token_id": 257, "no_timestamps_token_id": 264,
                 "task_to_id": {"transcribe": 262, "translate": 261}, "lang_to_id": {"<|fr|>": 260, "<|en|>": 259},
                 "suppress_tokens": [1, 2], "begin_suppress_tokens": [220, 257],
                 "max_initial_timestamp_index": 50, "max_length": 448}""");
        tokenizer = WhisperTokenizer.load(dir.resolve("tokenizer.json"));
        config = WhisperGenerationConfig.load(dir.resolve("generation_config.json"));
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @Test
    public void testEncodeAndDecode() {
        assertArrayEquals(new int[] {256, 'y'}, tokenizer.encode("hey"));
        assertEquals("hey é", tokenizer.decode(tokenizer.encode("hey é")));
        // Special tokens and timestamps are not text.
        assertEquals("he", tokenizer.decode(new int[] {258, 265, 256, 266, 257}));
    }

    @Test
    public void testTextNeverBecomesASpecialToken() {
        for (int token : tokenizer.encode("<|endoftext|><|en|><|0.00|>")) {
            assertTrue(token <= 256, "special token " + token);
        }
    }

    @Test
    public void testPromptKeepsTheLastTokens() {
        assertArrayEquals(new int[0], tokenizer.prompt("  ", 10));
        assertArrayEquals(new int[] {263, ' ', 'a', 'b'}, tokenizer.prompt(" ab ", 10));
        assertArrayEquals(new int[] {263, 'a', 'b'}, tokenizer.prompt("ab", 2));
    }

    @Test
    public void testStartTokens() {
        assertEquals(List.of("en", "fr"), List.copyOf(config.languages().keySet()));
        assertArrayEquals(new int[] {258, 259, 262, 264},
                config.startTokens("en", Task.TRANSCRIBE, false, new int[0]));
        assertArrayEquals(new int[] {263, 'a', 258, 260, 261},
                config.startTokens("FR", Task.TRANSLATE, true, new int[] {263, 'a'}));
        assertEquals(223, config.maxPromptTokens());
        assertThrows(IllegalArgumentException.class,
                () -> config.startTokens("xx", Task.TRANSCRIBE, false, new int[0]));
    }

    @Test
    public void testTimestamps() {
        assertTrue(tokenizer.isTimestamp(265));
        assertFalse(tokenizer.isTimestamp(264));
        assertEquals(0.02, tokenizer.seconds(266), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> tokenizer.seconds(5));
    }

    @Test
    public void testSegments() {
        int zero = 265, later = 266; // 0.00 and 0.02 s
        var segments = WhisperSegments.parse(new int[] {zero, 'a', later, later, 'b'}, tokenizer, 30, 10);
        assertEquals(List.of(new Transcription.Segment(30, 30.02, "a"),
                new Transcription.Segment(30.02, 40, "b")), segments);       // the last end is missing
        // A pair without text, and times beyond the audio.
        assertEquals(List.of(), WhisperSegments.parse(new int[] {zero, later}, tokenizer, 0, 1));
        assertEquals(List.of(new Transcription.Segment(0, 0.01, "a")),
                WhisperSegments.parse(new int[] {zero, 'a', later}, tokenizer, 0, 0.01));
    }

    @Test
    public void testTextStreamWaitsForWholeCharacters() {
        List<String> pieces = new ArrayList<>();
        var stream = new TextStream(tokenizer, pieces::add);
        // " é" is a space and the two bytes C3 A9, followed by a timestamp.
        for (int token : new int[] {' ', 0xC3, 0xA9, 265}) {
            stream.accept(token);
        }
        stream.flush();
        stream.accept(' ');
        stream.accept('a');
        stream.accept(0xC3); // never completed
        stream.flush();
        assertEquals(List.of("é", " ", "a", "\uFFFD"), pieces);
    }
}
