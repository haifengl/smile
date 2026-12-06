/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as
 * published by the Free Software Foundation, either version 3 of
 * the License, or (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.glm;

import org.junit.jupiter.api.Test;
import smile.llm.GpuMemoryException;
import static org.junit.jupiter.api.Assertions.*;

/** A CUDA out of memory in a rank fails only its request (HTTP 503); other failures are not rewritten. */
public class GlmOomTest {
    @Test
    public void testOutOfMemoryIsRecognisedInTheCauseChain() {
        var oom = new RuntimeException("rank failed", new RuntimeException("CUDA out of memory. Tried to allocate 2.00 GiB"));
        assertTrue(Glm.isOutOfMemory(oom));
        assertInstanceOf(GpuMemoryException.class, Glm.outOfMemoryFailure(oom));
    }

    @Test
    public void testOtherFailuresAreKept() {
        var other = new RuntimeException("illegal memory access");
        assertFalse(Glm.isOutOfMemory(other));
        assertSame(other, Glm.outOfMemoryFailure(other));
    }
}
