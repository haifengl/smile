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
package smile.vision.yolo.result;

/**
 * The class of every pixel of one image.
 *
 * @param imageWidth the image width.
 * @param imageHeight the image height.
 * @param classMap the class ids in row-major order.
 * @param timing the time spent.
 */
public record SemanticResult(int imageWidth, int imageHeight, int[] classMap, InferenceTiming timing) implements YoloResult {

    /**
     * Returns the class of a pixel.
     * @param x the column.
     * @param y the row.
     * @return the class id.
     */
    public int classAt(int x, int y) {
        return classMap[y * imageWidth + x];
    }
}
