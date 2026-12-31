/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.mistral;

import java.awt.image.BufferedImage;

/**
 * Preprocesses an image as {@code mistral-common} does for Pixtral: transparency over white; the longer side at most
 * {@code maxSize}; a grid of one token per {@code patch * merge} pixels that covers the image; the image stretched to
 * that grid with OpenCV's {@code INTER_AREA}; CLIP normalization.
 *
 * @author Haifeng Li
 */
final class Mistral5ImageProcessor {
    /** Largest accepted source image, to bound memory (width * height). */
    static final long MAX_SOURCE_PIXELS = 100_000_000L;
    private static final double[] MEAN = {0.48145466, 0.4578275, 0.40821073};
    private static final double[] STD = {0.26862954, 0.26130258, 0.27577711};

    /**
     * A preprocessed image.
     *
     * @param pixels {@code [3 * height * width]}: the normalized channels, each row by row.
     * @param width  the width in pixels, a multiple of {@code patch * merge}.
     * @param height the height in pixels.
     * @param gridWidth  the image tokens per row.
     * @param gridHeight the rows of image tokens.
     */
    record Pixels(float[] pixels, int width, int height, int gridWidth, int gridHeight) {
        /** The number of image tokens that take features. */
        int features() {
            return gridWidth * gridHeight;
        }
    }

    private final int step;
    private final int maxSize;

    Mistral5ImageProcessor(int patch, int merge, int maxSize) {
        this.step = patch * merge;
        this.maxSize = maxSize;
    }

    /** The token grid {@code (width, height)} of an image. */
    int[] grid(int width, int height) {
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("empty image " + width + "x" + height);
        }
        double ratio = Math.max((double) height / maxSize, (double) width / maxSize);
        if (ratio > 1) {
            // an extreme aspect ratio would otherwise round the shorter side to no pixels
            width = Math.max((int) Math.rint(width / ratio), 1);
            height = Math.max((int) Math.rint(height / ratio), 1);
        }
        return new int[]{(width - 1) / step + 1, (height - 1) / step + 1};
    }

    Pixels process(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        if ((long) width * height > MAX_SOURCE_PIXELS) {
            throw new IllegalArgumentException("image too large: " + width + "x" + height);
        }
        int[] grid = grid(width, height);
        int w = grid[0] * step;
        int h = grid[1] * step;
        float[][] planes = new float[3][width * height];
        int[] row = new int[width];
        boolean alpha = image.getColorModel().hasAlpha();
        for (int y = 0; y < height; y++) {
            image.getRGB(0, y, width, 1, row, 0, width);
            for (int x = 0; x < width; x++) {
                int argb = row[x];
                int a = alpha ? argb >>> 24 : 255;
                for (int c = 0; c < 3; c++) {
                    int v = argb >> (16 - 8 * c) & 0xff;
                    // over white, rounded as Pillow's paste does
                    planes[c][y * width + x] = a == 255 ? v : divide255(v * a + 255 * (255 - a));
                }
            }
        }
        float[] out = new float[3 * h * w];
        for (int c = 0; c < 3; c++) {
            float[] resized = resize(planes[c], width, height, w, h);
            float mean = (float) MEAN[c];
            float std = (float) STD[c];
            for (int i = 0; i < h * w; i++) {
                out[c * h * w + i] = (resized[i] / 255f - mean) / std;
            }
        }
        return new Pixels(out, w, h, grid[0], grid[1]);
    }

    private static int divide255(int value) {
        int t = value + 128;
        return ((t >> 8) + t) >> 8;
    }

    /** Per output index, the input indices and their weights. */
    private record Taps(int[][] index, float[][] weight) { }

    /**
     * {@code cv2.resize(.., INTER_AREA)} of one float channel. It averages over areas when neither side grows;
     * otherwise it is a linear interpolation with weights of its own.
     */
    static float[] resize(float[] in, int width, int height, int w, int h) {
        if (width == w && height == h) {
            return in.clone();
        }
        boolean area = width >= w && height >= h;
        Taps columns = area ? areaTaps(width, w) : linearTaps(width, w, true);
        Taps rows = area ? areaTaps(height, h) : linearTaps(height, h, false);
        float[] narrow = new float[height * w];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < w; x++) {
                float sum = 0;
                for (int k = 0; k < columns.index[x].length; k++) {
                    sum += in[y * width + columns.index[x][k]] * columns.weight[x][k];
                }
                narrow[y * w + x] = sum;
            }
        }
        float[] out = new float[h * w];
        for (int y = 0; y < h; y++) {
            for (int k = 0; k < rows.index[y].length; k++) {
                int from = rows.index[y][k] * w;
                float weight = rows.weight[y][k];
                for (int x = 0; x < w; x++) {
                    out[y * w + x] += narrow[from + x] * weight;
                }
            }
        }
        return out;
    }

    private static Taps areaTaps(int in, int out) {
        double scale = 1 / ((double) out / in);
        int[][] index = new int[out][];
        float[][] weight = new float[out][];
        int[] i = new int[(int) Math.ceil(scale) + 3];
        float[] a = new float[i.length];
        for (int d = 0; d < out; d++) {
            double from = d * scale;
            double to = from + scale;
            double cell = Math.min(scale, in - from);
            int first = (int) Math.ceil(from);
            int last = Math.min((int) Math.floor(to), in - 1);
            first = Math.min(first, last);
            int n = 0;
            if (first - from > 1e-3) {
                i[n] = first - 1;
                a[n++] = (float) ((first - from) / cell);
            }
            for (int s = first; s < last; s++) {
                i[n] = s;
                a[n++] = (float) (1.0 / cell);
            }
            if (to - last > 1e-3) {
                i[n] = last;
                a[n++] = (float) (Math.min(Math.min(to - last, 1.0), cell) / cell);
            }
            index[d] = java.util.Arrays.copyOf(i, n);
            weight[d] = java.util.Arrays.copyOf(a, n);
        }
        return new Taps(index, weight);
    }

    private static Taps linearTaps(int in, int out, boolean columns) {
        double inverse = (double) out / in;
        double scale = 1 / inverse;
        int[][] index = new int[out][];
        float[][] weight = new float[out][];
        for (int d = 0; d < out; d++) {
            int s = (int) Math.floor(d * scale);
            float f = (float) ((d + 1) - (s + 1) * inverse);
            f = f <= 0 ? 0f : f - (float) Math.floor(f);
            // OpenCV resets the fraction at the edges of a row, but only clamps the rows of a column
            if (columns && s >= in - 1) {
                f = 0;
                s = in - 1;
            }
            index[d] = new int[]{Math.min(s, in - 1), Math.min(s + 1, in - 1)};
            weight[d] = new float[]{1 - f, f};
        }
        return new Taps(index, weight);
    }
}
