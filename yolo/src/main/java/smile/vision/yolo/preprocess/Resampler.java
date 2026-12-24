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
package smile.vision.yolo.preprocess;

/**
 * Bilinear resizing of one image plane with pixel centers aligned, as OpenCV
 * (and PyTorch with {@code align_corners=False}) does, or with the triangle
 * filter that also averages when shrinking, as Pillow does.
 */
public final class Resampler {
    private Resampler() {
    }

    /** The source pixels and weights of every target pixel of one axis. */
    private record Axis(int[] start, float[][] weights) {
        static Axis of(int source, int target, double step, boolean antialias) {
            int[] start = new int[target];
            float[][] weights = new float[target][];
            double support = antialias ? Math.max(step, 1) : 1;
            for (int i = 0; i < target; i++) {
                double center = (i + 0.5) * step - 0.5;
                if (!antialias) center = Math.clamp(center, 0, source - 1);
                int first = Math.max(0, (int) Math.floor(center - support) + 1);
                int last = Math.min(source - 1, (int) Math.ceil(center + support) - 1);
                if (last < first) last = first = Math.clamp(Math.round(center), 0, source - 1);
                float[] w = new float[last - first + 1];
                double sum = 0;
                for (int j = first; j <= last; j++) {
                    double v = Math.max(0, 1 - Math.abs(j - center) / support);
                    w[j - first] = (float) v;
                    sum += v;
                }
                for (int j = 0; j < w.length; j++) w[j] = sum > 0 ? (float) (w[j] / sum) : 1f / w.length;
                start[i] = first;
                weights[i] = w;
            }
            return new Axis(start, weights);
        }
    }

    /**
     * Resizes a plane.
     *
     * @param source the values in row-major order.
     * @param width the source width.
     * @param height the source height.
     * @param targetWidth the target width.
     * @param targetHeight the target height.
     * @param antialias whether to average over all covered pixels when shrinking.
     * @return the resized values.
     */
    public static float[] bilinear(float[] source, int width, int height,
                                   int targetWidth, int targetHeight, boolean antialias) {
        return bilinear(source, width, 0, 0, width, height, targetWidth, targetHeight, antialias);
    }

    /**
     * Resizes a rectangle of a plane.
     *
     * @param source the values in row-major order.
     * @param stride the width of a source row.
     * @param x the left edge of the rectangle.
     * @param y the top edge of the rectangle.
     * @param width the width of the rectangle.
     * @param height the height of the rectangle.
     * @param targetWidth the target width.
     * @param targetHeight the target height.
     * @param antialias whether to average over all covered pixels when shrinking.
     * @return the resized values.
     */
    public static float[] bilinear(float[] source, int stride, int x, int y, int width, int height,
                                   int targetWidth, int targetHeight, boolean antialias) {
        Axis columns = Axis.of(width, targetWidth, (double) width / targetWidth, antialias);
        Axis rows = Axis.of(height, targetHeight, (double) height / targetHeight, antialias);
        float[] pass = new float[targetWidth * height];
        for (int r = 0; r < height; r++) {
            int offset = (y + r) * stride + x;
            for (int c = 0; c < targetWidth; c++) {
                float[] w = columns.weights[c];
                float sum = 0;
                for (int k = 0; k < w.length; k++) sum += w[k] * source[offset + columns.start[c] + k];
                pass[r * targetWidth + c] = sum;
            }
        }
        float[] target = new float[targetWidth * targetHeight];
        for (int r = 0; r < targetHeight; r++) {
            float[] w = rows.weights[r];
            for (int k = 0; k < w.length; k++) {
                int offset = (rows.start[r] + k) * targetWidth;
                for (int c = 0; c < targetWidth; c++) target[r * targetWidth + c] += w[k] * pass[offset + c];
            }
        }
        return target;
    }
}
