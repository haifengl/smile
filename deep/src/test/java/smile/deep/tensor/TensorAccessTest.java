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

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.CUDA;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Copying tensor data to Java: a request the native side cannot serve must throw, not terminate the JVM.
 *
 * @author Haifeng Li
 */
public class TensorAccessTest {
    @Test
    void testGivenUInt8TensorThenByteAccessorsReturnTheRawBytes() {
        try (var values = Tensor.of(new float[]{0, 1, 127, 128, 200, 255}, 6);
             var t = values.to(ScalarType.UInt8)) {
            assertArrayEquals(new byte[]{0, 1, 127, (byte) 128, (byte) 200, (byte) 255}, t.byteArray());
            assertEquals((byte) 200, t.getByte(4));
        }
    }

    @Test
    void testGivenWrongDtypeThenAccessorsThrow() {
        try (var t = Tensor.of(new long[]{1, 2}, 2)) {
            assertThrows(RuntimeException.class, t::byteArray);
            assertThrows(RuntimeException.class, t::shortArray);
            assertThrows(RuntimeException.class, t::intArray);
            assertThrows(RuntimeException.class, t::floatArray);
            assertThrows(RuntimeException.class, t::doubleArray);
            assertArrayEquals(new long[]{1, 2}, t.longArray());
        }
    }

    @Test
    void testGivenSeveralElementsThenItemThrows() {
        try (var t = Tensor.ones(2); var one = Tensor.ones(1)) {
            assertThrows(RuntimeException.class, t::floatValue);
            assertThrows(RuntimeException.class, t::longValue);
            assertThrows(RuntimeException.class, t::boolValue);
            assertEquals(1.0f, one.floatValue(), "an earlier failure must not stick");
        }
    }

    @Test
    @Tag("cuda")
    void testGivenCudaTensorThenHostAccessThrows() {
        assumeTrue(CUDA.isAvailable(), "CUDA is not available");
        try (var host = Tensor.ones(4); var t = host.to(Device.CUDA())) {
            var error = assertThrows(RuntimeException.class, t::floatArray);
            assertTrue(error.getMessage().contains("host memory"), error.getMessage());
        }
    }
}
