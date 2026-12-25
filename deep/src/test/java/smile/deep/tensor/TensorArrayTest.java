/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.tensor;

import org.junit.jupiter.api.Test;
import smile.util.AutoScope;
import static org.junit.jupiter.api.Assertions.*;

/** The copies of tensors to Java arrays, whatever the memory layout. */
public class TensorArrayTest {
    /** [[0, 1, 2], [3, 4, 5]] */
    private static Tensor matrix() {
        return Tensor.of(new float[] {0, 1, 2, 3, 4, 5}, 2, 3);
    }

    @Test
    public void testContiguousView() {
        assertArrayEquals(new float[] {3, 4, 5}, matrix().narrow(0, 1, 1).floatArray());
        assertArrayEquals(new float[] {0, 1, 2, 3, 4, 5}, matrix().reshape(3, 2).floatArray());
    }

    @Test
    public void testNonContiguousView() {
        assertArrayEquals(new float[] {0, 3, 1, 4, 2, 5}, matrix().transpose(0, 1).floatArray());
        assertArrayEquals(new float[] {1, 4}, matrix().narrow(1, 1, 1).floatArray());
    }

    @Test
    public void testCopyOfATransposeKeepsTheOrder() {
        assertArrayEquals(new float[] {0, 3, 1, 4, 2, 5}, matrix().transpose(0, 1).copy().floatArray());
    }

    @Test
    public void testEveryType() {
        Tensor x = Tensor.of(new int[] {0, 1, 2, 3}, 2, 2).transpose(0, 1);
        assertArrayEquals(new int[] {0, 2, 1, 3}, x.intArray());
        assertArrayEquals(new long[] {0, 2, 1, 3}, x.to(ScalarType.Int64).longArray());
        assertArrayEquals(new short[] {0, 2, 1, 3}, x.to(ScalarType.Int16).shortArray());
        assertArrayEquals(new byte[] {0, 2, 1, 3}, x.to(ScalarType.Int8).byteArray());
        assertArrayEquals(new double[] {0, 2, 1, 3}, x.to(ScalarType.Double).doubleArray());
        assertArrayEquals(new byte[] {0, 1, 1, 1}, x.to(ScalarType.Bool).byteArray());
    }

    @Test
    public void testInsideAScope() {
        Tensor x = matrix().transpose(0, 1);
        try (AutoScope scope = new AutoScope()) {
            Tensor.push(scope);
            try {
                assertEquals(3, x.floatArray()[1]);
                assertEquals(3, x.floatArray()[1]);
            } finally {
                Tensor.pop();
            }
        }
        assertEquals(3, x.floatArray()[1]);
    }
}
