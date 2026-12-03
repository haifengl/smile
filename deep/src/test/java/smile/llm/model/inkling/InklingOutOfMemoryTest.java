/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.inkling;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link InklingTp#isOutOfMemory}: the draft is optional, so a CUDA out-of-memory error raised by draft code must be
 * recognized (anywhere in the cause chain, whatever the case) and nothing else may be mistaken for it.
 *
 * @author Haifeng Li
 */
public class InklingOutOfMemoryTest {
    @Test
    public void testGivenCudaOutOfMemoryThenItIsRecognized() {
        assertTrue(InklingTp.isOutOfMemory(new RuntimeException("CUDA out of memory. Tried to allocate 192.00 MiB. GPU 1 has a total capacity")));
        assertTrue(InklingTp.isOutOfMemory(new IllegalStateException("aten::linear: CUDA Out Of Memory.")));
        String longText = "CUDA out of memory. " + "x".repeat(6000);                 // the native text exceeds 4096 bytes
        assertTrue(InklingTp.isOutOfMemory(new RuntimeException(longText)));
    }

    @Test
    public void testGivenWrappedCauseThenItIsFoundAndOtherErrorsAreNot() {
        Throwable wrapped = new java.util.concurrent.CompletionException(
                new java.util.concurrent.ExecutionException(new RuntimeException("CUDA out of memory. Tried to allocate 4.54 GiB")));
        assertTrue(InklingTp.isOutOfMemory(wrapped));
        assertFalse(InklingTp.isOutOfMemory(new RuntimeException("index out of bounds")));
        assertFalse(InklingTp.isOutOfMemory(new RuntimeException((String) null)));
        assertFalse(InklingTp.isOutOfMemory(null));
        assertFalse(InklingTp.isOutOfMemory(new IllegalArgumentException("draft context exceeds the capacity 64")));
    }
}
