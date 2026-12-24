/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE YOLO is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE YOLO is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE YOLO. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.vision.yolo.backend;

/**
 * An output of the network in host memory.
 *
 * @param name the output name.
 * @param shape the shape, with the batch first.
 * @param data the values in row-major order.
 */
public record RawTensor(String name, long[] shape, float[] data) {
    /**
     * Returns the number of values of one image.
     * @return the size.
     */
    public int sizePerImage() {
        return data.length / (int) shape[0];
    }
}
