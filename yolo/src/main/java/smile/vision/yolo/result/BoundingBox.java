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
 * An axis-aligned box.
 *
 * @param x1 the left edge.
 * @param y1 the top edge.
 * @param x2 the right edge.
 * @param y2 the bottom edge.
 */
public record BoundingBox(float x1, float y1, float x2, float y2) {

    /**
     * Returns the width.
     * @return the width.
     */
    public float width() {
        return Math.max(0, x2 - x1);
    }

    /**
     * Returns the height.
     * @return the height.
     */
    public float height() {
        return Math.max(0, y2 - y1);
    }

    /**
     * Returns the area.
     * @return the area.
     */
    public float area() {
        return width() * height();
    }

    /**
     * Returns the intersection over union with another box.
     * @param other the other box.
     * @return a value in [0, 1].
     */
    public float iou(BoundingBox other) {
        float w = Math.min(x2, other.x2) - Math.max(x1, other.x1);
        float h = Math.min(y2, other.y2) - Math.max(y1, other.y1);
        if (w <= 0 || h <= 0) return 0;
        float intersection = w * h;
        return intersection / (area() + other.area() - intersection);
    }
}
