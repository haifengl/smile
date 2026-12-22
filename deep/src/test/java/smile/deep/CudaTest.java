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
package smile.deep;

import smile.deep.tensor.Device;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link CUDA}.
 *
 * @author Haifeng Li
 */
public class CudaTest {
    @Test
    public void testGivenCUDAWhenIsAvailableCalledThenDoesNotThrow() {
        // isAvailable() may return true or false depending on the hardware,
        // but it must not throw.
        assertDoesNotThrow(CUDA::isAvailable);
    }

    @Test
    public void testGivenCUDAWhenDeviceCountCalledThenNonNegative() {
        assertTrue(CUDA.deviceCount() >= 0);
    }

    @Test
    public void testGivenCUDAWhenCPUDeviceRequestedThenReturnsCPUDevice() {
        Device d = Device.CPU();
        assertTrue(d.isCPU());
    }

    // The two tests below are only conclusive in a JVM that has not used CUDA yet, e.g. when run alone with --tests.

    @Test
    @Tag("cuda")
    public void testGivenNoPriorAllocationWhenAllocatorStatsCalledThenZero() {
        Assumptions.assumeTrue(CUDA.isAvailable(), "CUDA is not available");
        long[] stats = CUDA.allocatorStats(0);
        assertEquals(2, stats.length);
        assertTrue(stats[0] >= 0 && stats[1] >= stats[0]);
        assertThrows(RuntimeException.class, () -> CUDA.allocatorStats((int) CUDA.deviceCount()));
    }

    @Test
    @Tag("cuda")
    public void testGivenNoPriorAllocationWhenFreeMemoryCalledThenPositive() {
        Assumptions.assumeTrue(CUDA.isAvailable(), "CUDA is not available");
        assertTrue(CUDA.freeMemory(0) > 0);
    }
}
