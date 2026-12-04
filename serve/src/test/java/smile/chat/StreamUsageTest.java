/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.chat;

import java.util.List;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import smile.llm.ChatCompletion;
import smile.llm.FinishReason;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code stream_options.include_usage}: parsing of the request option and the shape of the usage chunk (no Quarkus bootstrap).
 */
public class StreamUsageTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    public void testGivenStreamOptionsThenIncludeUsageIsParsed() throws Exception {
        CompletionRequest on = mapper.readValue(
                "{\"stream\":true,\"stream_options\":{\"include_usage\":true,\"include_obfuscation\":false}}", CompletionRequest.class);
        assertTrue(on.includeUsage());
        CompletionRequest off = mapper.readValue("{\"stream\":true,\"stream_options\":{\"include_usage\":false}}", CompletionRequest.class);
        assertFalse(off.includeUsage());
        assertFalse(mapper.readValue("{\"stream\":true}", CompletionRequest.class).includeUsage());
        assertFalse(mapper.readValue("{\"stream\":true,\"stream_options\":null}", CompletionRequest.class).includeUsage());
    }

    @Test
    public void testGivenCompletionThenUsageChunkHasNoChoicesAndTheTokenCounts() throws Exception {
        ChatCompletion completion = new ChatCompletion("m", "hi", new int[]{1, 2, 3}, new int[]{4, 5}, FinishReason.stop, null, null);
        ChatCompletionChunk chunk = ChatCompletionChunk.usage("id1", 7L, "m", ChatCompletionObject.usageOf(completion));
        JsonNode json = mapper.readTree(mapper.writeValueAsString(chunk));
        assertEquals("chat.completion.chunk", json.get("object").asText());
        assertTrue(json.get("choices").isArray());
        assertEquals(0, json.get("choices").size());
        assertEquals(3, json.get("usage").get("prompt_tokens").asInt());
        assertEquals(2, json.get("usage").get("completion_tokens").asInt());
        assertEquals(5, json.get("usage").get("total_tokens").asInt());
    }

    @Test
    public void testGivenOrdinaryChunkThenItCarriesNoUsageField() throws Exception {
        var choice = new ChatCompletionChunk.Choice(0, new ChatCompletionChunk.Delta(null, "x"), null, null);
        String json = mapper.writeValueAsString(new ChatCompletionChunk("id", "chat.completion.chunk", 1L, "m", List.of(choice)));
        assertFalse(json.contains("usage"), json);
    }
}
