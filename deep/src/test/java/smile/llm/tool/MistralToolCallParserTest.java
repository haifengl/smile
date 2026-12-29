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
package smile.llm.tool;

import org.junit.jupiter.api.Test;
import smile.llm.FinishReason;

import static org.junit.jupiter.api.Assertions.*;

/** Tool calls in the Mistral 5 wire format. */
public class MistralToolCallParserTest {
    @Test
    public void testGivenReasoningAndTwoCallsThenBothAreParsed() {
        var result = new MistralToolCallParser().parse("<think>two cities</think>Checking."
                + "[TOOL_CALLS]get_weather[ARGS]{\"city\": \"Paris\"}[TOOL_CALLS]get_weather[ARGS]{\"city\": \"Rome\"}", false);
        assertEquals(2, result.toolCalls().size());
        assertEquals("get_weather", result.toolCalls().get(0).function().name());
        assertTrue(result.toolCalls().get(1).function().arguments().contains("Rome"));
        assertEquals("Checking.", result.content());
    }

    @Test
    public void testGivenPlainTextThenNoCalls() {
        var result = new MistralToolCallParser().parse("Paris is sunny.", false);
        assertFalse(result.hasToolCalls());
    }
}
