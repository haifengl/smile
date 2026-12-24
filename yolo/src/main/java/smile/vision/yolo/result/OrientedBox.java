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
 * A rotated box.
 *
 * @param cx the center column.
 * @param cy the center row.
 * @param width the width.
 * @param height the height.
 * @param angle the rotation in radians.
 */
public record OrientedBox(float cx, float cy, float width, float height, float angle) {

    /**
     * Returns the corners as {x0, y0, x1, y1, x2, y2, x3, y3}.
     * @return the corners.
     */
    public float[] xyxyxyxy() {
        double cos = Math.cos(angle), sin = Math.sin(angle);
        double ux = width / 2 * cos, uy = width / 2 * sin;
        double vx = -height / 2 * sin, vy = height / 2 * cos;
        return new float[] {
                (float) (cx + ux + vx), (float) (cy + uy + vy), (float) (cx + ux - vx), (float) (cy + uy - vy),
                (float) (cx - ux - vx), (float) (cy - uy - vy), (float) (cx - ux + vx), (float) (cy - uy + vy)};
    }
}
