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
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code generation_config.json} of a Whisper checkpoint: the special tokens
 * that start a decode and the tokens that it must not produce.
 *
 * @param languages the token of every language code, in the order of their ids.
 * @param startOfTranscript the first token of a decode.
 * @param endOfText the token that ends a decode.
 * @param transcribe the task token of transcription.
 * @param translate the task token of translation into English.
 * @param noTimestamps the token that turns timestamps off.
 * @param suppress the tokens that are never produced.
 * @param beginSuppress the tokens that are not produced first.
 * @param maxInitialTimestampIndex the latest time, in timestamp steps, of the first timestamp.
 * @param maxLength the largest number of tokens of a decode, start tokens included.
 *
 * @author Haifeng Li
 */
public record WhisperGenerationConfig(Map<String, Integer> languages, int startOfTranscript, int endOfText,
                                      int transcribe, int translate, int noTimestamps,
                                      int[] suppress, int[] beginSuppress,
                                      int maxInitialTimestampIndex, int maxLength) {
    /** What to produce. */
    public enum Task {
        /** Text in the language that is spoken. */
        TRANSCRIBE,
        /** English text. */
        TRANSLATE
    }

    /**
     * Reads a generation config.
     *
     * @param path the file.
     * @return the config.
     * @throws IOException if the file cannot be read or lacks a field.
     */
    public static WhisperGenerationConfig load(Path path) throws IOException {
        JsonNode root = new ObjectMapper().readTree(path.toFile());
        Map<String, Integer> languages = new LinkedHashMap<>();
        root.path("lang_to_id").properties().stream()
                .sorted(java.util.Comparator.comparingInt(e -> e.getValue().asInt()))
                // "<|en|>" to "en"
                .forEach(e -> languages.put(e.getKey().replace("<|", "").replace("|>", ""), e.getValue().asInt()));
        if (languages.isEmpty()) {
            throw new IOException("No lang_to_id in " + path);
        }
        return new WhisperGenerationConfig(languages,
                required(root, "decoder_start_token_id", path),
                required(root, "eos_token_id", path),
                required(root.path("task_to_id"), "transcribe", path),
                required(root.path("task_to_id"), "translate", path),
                required(root, "no_timestamps_token_id", path),
                ids(root.path("suppress_tokens")),
                ids(root.path("begin_suppress_tokens")),
                required(root, "max_initial_timestamp_index", path),
                required(root, "max_length", path));
    }

    private static int required(JsonNode node, String field, Path path) throws IOException {
        JsonNode value = node.path(field);
        if (!value.isNumber()) {
            throw new IOException("No " + field + " in " + path);
        }
        return value.asInt();
    }

    private static int[] ids(JsonNode array) {
        int[] ids = new int[array.size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = array.get(i).asInt();
        }
        return ids;
    }

    /**
     * Returns the token of a language.
     *
     * @param language an ISO 639 code such as {@code "en"}.
     * @return the token id.
     * @throws IllegalArgumentException if the model does not know the language.
     */
    public int language(String language) {
        Integer id = language == null ? null : languages.get(language.toLowerCase(Locale.ROOT));
        if (id == null) {
            throw new IllegalArgumentException("Unsupported language: " + language);
        }
        return id;
    }

    /**
     * Returns the tokens that start a decode.
     *
     * @param language the language that is spoken.
     * @param task what to produce.
     * @param timestamps whether the output has timestamps.
     * @param prompt the tokens of {@link WhisperTokenizer#prompt}, empty for none.
     * @return the start tokens.
     */
    public int[] startTokens(String language, Task task, boolean timestamps, int[] prompt) {
        int[] start = {startOfTranscript, language(language),
                task == Task.TRANSCRIBE ? transcribe : translate, noTimestamps};
        int length = timestamps ? 3 : 4;
        int[] tokens = Arrays.copyOf(prompt, prompt.length + length);
        System.arraycopy(start, 0, tokens, prompt.length, length);
        return tokens;
    }

    /**
     * Returns the largest number of tokens of a prompt's text.
     *
     * @return the limit.
     */
    public int maxPromptTokens() {
        return maxLength / 2 - 1;
    }
}
