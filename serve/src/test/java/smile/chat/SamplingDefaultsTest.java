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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link SamplingDefaults}: the precedence property > {@code generation_config.json} > 1.0
 * and the handling of bad values, and for how a request leaves temperature / top_p unset.
 *
 * @author Haifeng Li
 */
public class SamplingDefaultsTest {
    private static final Optional<Double> NONE = Optional.empty();

    private static Path withConfig(Path dir, String json) throws Exception {
        Files.writeString(dir.resolve("generation_config.json"), json);
        return dir;
    }

    @Test
    public void testGivenNothingConfiguredThenFallbackIsOne(@TempDir Path dir) {
        SamplingDefaults d = SamplingDefaults.resolve(dir, NONE, NONE);
        assertEquals(1.0, d.temperature());
        assertEquals(1.0, d.topP());
        assertEquals(1.0, SamplingDefaults.resolve(null, NONE, NONE).temperature());
    }

    @Test
    public void testGivenGenerationConfigThenModelDefaultsApply(@TempDir Path dir) throws Exception {
        withConfig(dir, "{\"temperature\": 0.6, \"top_p\": 0.95, \"top_k\": 20, \"do_sample\": true}");
        SamplingDefaults d = SamplingDefaults.resolve(dir, NONE, NONE);
        assertEquals(0.6, d.temperature());
        assertEquals(0.95, d.topP());
        assertTrue(d.source().contains("generation_config.json"));
    }

    @Test
    public void testGivenPartialGenerationConfigThenMissingValueFallsBack(@TempDir Path dir) throws Exception {
        withConfig(dir, "{\"temperature\": 0.3}");
        SamplingDefaults d = SamplingDefaults.resolve(dir, NONE, NONE);
        assertEquals(0.3, d.temperature());
        assertEquals(1.0, d.topP());
    }

    @Test
    public void testGivenPropertiesThenTheyBeatGenerationConfig(@TempDir Path dir) throws Exception {
        withConfig(dir, "{\"temperature\": 0.6, \"top_p\": 0.95}");
        SamplingDefaults d = SamplingDefaults.resolve(dir, Optional.of(0.2), Optional.of(0.8));
        assertEquals(0.2, d.temperature());
        assertEquals(0.8, d.topP());
        assertTrue(d.source().contains("smile.chat.temperature"));
        // only one overridden: the other still comes from the file
        SamplingDefaults one = SamplingDefaults.resolve(dir, Optional.of(0.0), NONE);
        assertEquals(0.0, one.temperature(), "0 is greedy and must be accepted");
        assertEquals(0.95, one.topP());
    }

    @Test
    public void testGivenInvalidValuesThenTheyAreIgnored(@TempDir Path dir) throws Exception {
        withConfig(dir, "{\"temperature\": -1, \"top_p\": 0}");
        SamplingDefaults d = SamplingDefaults.resolve(dir, NONE, NONE);
        assertEquals(1.0, d.temperature());
        assertEquals(1.0, d.topP());

        withConfig(dir, "{\"temperature\": 0.6, \"top_p\": 0.9}");
        SamplingDefaults e = SamplingDefaults.resolve(dir, Optional.of(-0.5), Optional.of(1.5));
        assertEquals(0.6, e.temperature(), "an invalid property falls through to the file");
        assertEquals(0.9, e.topP());

        assertEquals(1.0, SamplingDefaults.resolve(null, Optional.of(Double.NaN), Optional.of(Double.NaN)).temperature());
    }

    @Test
    public void testGivenMalformedOrOddGenerationConfigThenFallbackWithoutFailing(@TempDir Path dir) throws Exception {
        withConfig(dir, "{ not json");
        assertEquals(1.0, SamplingDefaults.resolve(dir, NONE, NONE).temperature());
        withConfig(dir, "{\"temperature\": \"hot\", \"top_p\": null}");
        SamplingDefaults d = SamplingDefaults.resolve(dir, NONE, NONE);
        assertEquals(1.0, d.temperature());
        assertEquals(1.0, d.topP());
        withConfig(dir, "[]");
        assertEquals(1.0, SamplingDefaults.resolve(dir, NONE, NONE).temperature());
    }

    @Test
    public void testCheckpointDir(@TempDir Path dir) {
        assertEquals(Optional.of(dir), SamplingDefaults.checkpointDir(dir.toString()));
        assertTrue(SamplingDefaults.checkpointDir(null).isEmpty());
        assertTrue(SamplingDefaults.checkpointDir("  ").isEmpty());
        assertTrue(SamplingDefaults.checkpointDir(dir.resolve("missing").toString()).isEmpty());
    }

    @Test
    public void testGivenRequestWithoutSamplingFieldsThenTheyAreUnset() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        CompletionRequest bare = mapper.readValue("{\"messages\": []}", CompletionRequest.class);
        assertNull(bare.temperature);
        assertNull(bare.topP);
        CompletionRequest set = mapper.readValue("{\"messages\": [], \"temperature\": 0, \"top_p\": 0.5}", CompletionRequest.class);
        assertEquals(0.0, set.temperature);
        assertEquals(0.5, set.topP);
        CompletionRequest nulls = mapper.readValue("{\"messages\": [], \"temperature\": null}", CompletionRequest.class);
        assertNull(nulls.temperature);
    }
}
