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
package smile.serve.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link CompletionRequest} max-token resolution
 * (no Quarkus bootstrap required).
 */
public class CompletionRequestTest {

    @Test
    public void testGivenMaxCompletionTokensWhenResolvedThenTakesPrecedence() {
        CompletionRequest request = new CompletionRequest();
        assertEquals(900, request.resolveMaxTokens(1000, 100));

        request.maxTokens = 100;
        assertEquals(100, request.resolveMaxTokens(1000, 100));

        request.maxCompletionTokens = 50;
        assertEquals(50, request.resolveMaxTokens(1000, 100));
    }

    @Test
    public void testGivenNoMaxTokensWhenResolvedThenUsesRemainingContext() {
        CompletionRequest request = new CompletionRequest();
        assertFalse(request.hasExplicitMaxTokens());
        assertEquals(0, request.resolveMaxTokens(100, 100));
        assertEquals(0, request.resolveMaxTokens(100, 150));
        assertEquals(4096, request.resolveMaxTokens(8192, 4096));
    }

    @Test
    public void testGivenExplicitMaxTokensWhenExceedsContextThenCapped() {
        CompletionRequest request = new CompletionRequest();
        request.maxTokens = 10_000;
        // prompt(100) + max_tokens must be <= maxSeqLen(1000)
        assertEquals(900, request.resolveMaxTokens(1000, 100));

        request.maxCompletionTokens = 5_000;
        assertEquals(900, request.resolveMaxTokens(1000, 100));
    }
}
