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

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Turns images into network input. */
public final class YoloPreprocessor {
    /** The gray level of the padding around a letterboxed image. */
    private static final float PADDING = 114f;

    private YoloPreprocessor() {
    }

    /**
     * Scales every image into the input without changing its aspect ratio,
     * and pads the rest.
     *
     * @param images the images.
     * @param height the input height.
     * @param width the input width.
     * @return the batch.
     */
    public static PreprocessedBatch letterbox(List<BufferedImage> images, int height, int width) {
        float[] data = new float[Math.multiplyExact(images.size() * 3, height * width)];
        Arrays.fill(data, PADDING / 255);
        var transforms = new ArrayList<LetterboxTransform>(images.size());
        for (int i = 0; i < images.size(); i++) {
            BufferedImage image = images.get(i);
            var t = LetterboxTransform.of(image.getWidth(), image.getHeight(), width, height);
            float[][] rgb = planes(image);
            for (int c = 0; c < 3; c++) {
                int w = t.resizedWidth(), h = t.resizedHeight();
                float[] plane = Resampler.bilinear(rgb[c], image.getWidth(), image.getHeight(), w, h, false);
                int offset = (i * 3 + c) * height * width;
                for (int y = 0; y < h; y++) {
                    for (int x = 0; x < w; x++) {
                        data[offset + (y + t.padTop()) * width + x + t.padLeft()] = Math.round(plane[y * w + x]) / 255f;
                    }
                }
            }
            transforms.add(t);
        }
        return new PreprocessedBatch(data, new long[] {images.size(), 3, height, width}, transforms);
    }

    /**
     * Scales the shorter side of every image to the input and keeps the center,
     * as classifiers are trained.
     *
     * @param images the images.
     * @param height the input height.
     * @param width the input width.
     * @return the batch.
     */
    public static PreprocessedBatch centerCrop(List<BufferedImage> images, int height, int width) {
        float[] data = new float[Math.multiplyExact(images.size() * 3, height * width)];
        var transforms = new ArrayList<LetterboxTransform>(images.size());
        int size = Math.max(height, width);
        for (int i = 0; i < images.size(); i++) {
            BufferedImage image = images.get(i);
            int iw = image.getWidth(), ih = image.getHeight();
            int w = iw <= ih ? size : (int) ((long) size * iw / ih);
            int h = iw <= ih ? (int) ((long) size * ih / iw) : size;
            int left = (int) Math.rint((w - width) / 2.0), top = (int) Math.rint((h - height) / 2.0);
            float[][] rgb = planes(image);
            for (int c = 0; c < 3; c++) {
                float[] plane = Resampler.bilinear(rgb[c], iw, ih, w, h, true);
                int offset = (i * 3 + c) * height * width;
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < width; x++) {
                        data[offset + y * width + x] = Math.round(plane[(y + top) * w + x + left]) / 255f;
                    }
                }
            }
            transforms.add(new LetterboxTransform(iw, ih, width, height, (double) w / iw, (double) h / ih, -left, -top));
        }
        return new PreprocessedBatch(data, new long[] {images.size(), 3, height, width}, transforms);
    }

    /**
     * Resizes every image to the input, changing its aspect ratio if needed, as
     * depth models are trained.
     *
     * @param images the images.
     * @param height the input height.
     * @param width the input width.
     * @return the batch.
     */
    public static PreprocessedBatch stretch(List<BufferedImage> images, int height, int width) {
        float[] data = new float[Math.multiplyExact(images.size() * 3, height * width)];
        var transforms = new ArrayList<LetterboxTransform>(images.size());
        for (int i = 0; i < images.size(); i++) {
            BufferedImage image = images.get(i);
            int iw = image.getWidth(), ih = image.getHeight();
            float[][] rgb = planes(image);
            for (int c = 0; c < 3; c++) {
                float[] plane = Resampler.bilinear(rgb[c], iw, ih, width, height, false);
                int offset = (i * 3 + c) * height * width;
                for (int p = 0; p < plane.length; p++) data[offset + p] = Math.round(plane[p]) / 255f;
            }
            transforms.add(new LetterboxTransform(iw, ih, width, height, (double) width / iw, (double) height / ih, 0, 0));
        }
        return new PreprocessedBatch(data, new long[] {images.size(), 3, height, width}, transforms);
    }

    /** The red, green and blue planes in [0, 255]. */
    private static float[][] planes(BufferedImage image) {
        int w = image.getWidth(), h = image.getHeight();
        float[][] planes = new float[3][w * h];
        // getRGB would convert gray from linear light and brighten it.
        boolean gray = image.getType() == BufferedImage.TYPE_BYTE_GRAY;
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            if (gray) {
                image.getRaster().getSamples(0, y, w, 1, 0, row);
            } else {
                image.getRGB(0, y, w, 1, row, 0, w);
            }
            for (int x = 0; x < w; x++) {
                int p = gray ? row[x] * 0x010101 : row[x];
                planes[0][y * w + x] = (p >> 16) & 0xff;
                planes[1][y * w + x] = (p >> 8) & 0xff;
                planes[2][y * w + x] = p & 0xff;
            }
        }
        return planes;
    }
}
