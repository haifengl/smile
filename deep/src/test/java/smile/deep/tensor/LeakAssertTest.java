/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.tensor;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.CUDA;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * @author Haifeng Li
 */
public class LeakAssertTest {
    @Test
    void testGivenClosedTensorsThenNoLeakIsReported() {
        LeakAssert.assertNoLeak(2_000, () -> Tensor.ones(16 * 1024).close());
    }

    @Test
    void testGivenRetainedTensorsThenLeakIsReported() {
        List<Tensor> retained = new ArrayList<>();
        try {
            // 64 MB each: beyond glibc's largest mmap threshold, so that every tensor is freshly mapped and cannot hide
            // in memory the allocator kept from earlier tests. Random, so that macOS cannot compress them out of the RSS.
            assertThrows(AssertionError.class,
                    () -> LeakAssert.assertNoLeak(10, () -> retained.add(Tensor.rand(16 * 1024 * 1024))));
        } finally {
            retained.forEach(Tensor::close);
        }
    }

    @Test
    @Tag("cuda")
    void testGivenRetainedCudaTensorsThenCudaLeakIsReported() {
        assumeTrue(CUDA.isAvailable(), "CUDA is not available");
        List<Tensor> retained = new ArrayList<>();
        try {
            var error = assertThrows(AssertionError.class, () -> LeakAssert.assertNoLeak(200, () -> {
                try (var host = Tensor.ones(16 * 1024)) {
                    retained.add(host.to(Device.CUDA()));
                }
            }));
            assertTrue(error.getMessage().startsWith("CUDA"), error.getMessage());
        } finally {
            retained.forEach(Tensor::close);
        }
    }
}
