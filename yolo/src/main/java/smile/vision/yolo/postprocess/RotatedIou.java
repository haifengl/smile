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
package smile.vision.yolo.postprocess;

import smile.vision.yolo.result.OrientedBox;

/** Intersection over union of rotated boxes by clipping one polygon with the other. */
public final class RotatedIou {
    private RotatedIou() {
    }

    /**
     * Returns the intersection over union.
     * @param a a box.
     * @param b another box.
     * @return a value in [0, 1].
     */
    public static double of(OrientedBox a, OrientedBox b) {
        double[] polygon = toDouble(a.xyxyxyxy());
        double[] clip = toDouble(b.xyxyxyxy());
        // The corner order of xyxyxyxy gives a fixed orientation for positive sizes.
        double orientation = Math.signum(area(clip));
        for (int i = 0; i < 4 && polygon.length > 0; i++) {
            polygon = clip(polygon, clip[2 * i], clip[2 * i + 1],
                    clip[(2 * i + 2) % 8], clip[(2 * i + 3) % 8], orientation);
        }
        double intersection = polygon.length < 6 ? 0 : Math.abs(area(polygon));
        double union = (double) a.width() * a.height() + (double) b.width() * b.height() - intersection;
        return union <= 0 ? 0 : intersection / union;
    }

    private static double[] toDouble(float[] values) {
        double[] result = new double[values.length];
        for (int i = 0; i < values.length; i++) result[i] = values[i];
        return result;
    }

    private static double area(double[] p) {
        double sum = 0;
        for (int i = 0; i < p.length; i += 2) {
            int j = (i + 2) % p.length;
            sum += p[i] * p[j + 1] - p[j] * p[i + 1];
        }
        return sum / 2;
    }

    /** Keeps the part of a polygon on the inner side of the line a-b. */
    private static double[] clip(double[] p, double ax, double ay, double bx, double by, double orientation) {
        double[] result = new double[p.length * 2];
        int n = 0;
        for (int i = 0; i < p.length; i += 2) {
            int j = (i + 2) % p.length;
            double s = orientation * ((bx - ax) * (p[i + 1] - ay) - (by - ay) * (p[i] - ax));
            double e = orientation * ((bx - ax) * (p[j + 1] - ay) - (by - ay) * (p[j] - ax));
            if (s >= 0) {
                result[n++] = p[i];
                result[n++] = p[i + 1];
            }
            if ((s >= 0) != (e >= 0)) {
                double t = s / (s - e);
                result[n++] = p[i] + t * (p[j] - p[i]);
                result[n++] = p[i + 1] + t * (p[j + 1] - p[i + 1]);
            }
        }
        return java.util.Arrays.copyOf(result, n);
    }
}
