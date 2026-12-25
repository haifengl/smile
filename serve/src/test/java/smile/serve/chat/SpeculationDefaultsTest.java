/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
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
package smile.serve.chat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The automatic speculation limit ({@code smile.chat.speculative-max-concurrency=0}) of a model that has no measured limit is
 * the batch size, and never below 1.
 */
class SpeculationDefaultsTest {
    @Test
    void unknownModelUsesTheBatchSize() {
        assertEquals(4, ChatService.defaultSpeculators(new Object(), 4));
        assertEquals(32, ChatService.defaultSpeculators(new Object(), 32));
        assertEquals(1, ChatService.defaultSpeculators(new Object(), 0));
    }
}
