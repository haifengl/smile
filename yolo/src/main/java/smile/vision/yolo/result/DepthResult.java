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
 * The depth of every pixel of one image.
 *
 * @param imageWidth the image width.
 * @param imageHeight the image height.
 * @param depthMap the values in row-major order.
 * @param minDepth the smallest value.
 * @param maxDepth the largest value.
 * @param space the meaning of the values.
 * @param timing the time spent.
 */
public record DepthResult(int imageWidth, int imageHeight, float[] depthMap, float minDepth, float maxDepth, DepthSpace space, InferenceTiming timing) implements YoloResult {

    /**
     * Returns the value of a pixel.
     * @param x the column.
     * @param y the row.
     * @return the value.
     */
    public float depthAt(int x, int y) {
        return depthMap[y * imageWidth + x];
    }
}
