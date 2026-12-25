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
package smile.ocr.model.minicpmocr;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.awt.image.Raster;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * The image processor of MiniCPM-OCR, as in {@code transformers}: a page is
 * resized to an overview of about 448 by 448 pixels in area and, if it is
 * larger, also to a grid of at most 9 tiles; all are cut into patches of 14 by
 * 14 pixels and scaled to [-1, 1]. Resizing is antialiased bicubic with the
 * integer arithmetic of torchvision, so the pixels match the reference.
 *
 * @author Haifeng Li
 */
final class ImageProcessor {
    static final int PATCH = 14;
    /** Two patches a side are merged into one token. */
    private static final int FACTOR = PATCH * 2;
    private static final int SCALE = 448;
    private static final int MAX_SLICES = 9;
    /** Refuses to decode larger images, whose decoding would exhaust memory. */
    private static final long MAX_PIXELS = 64L << 20;

    /** An image of interleaved 8-bit RGB samples. */
    record Rgb(int width, int height, byte[] data) {
        Rgb crop(int x, int y, int w, int h) {
            byte[] out = new byte[w * h * 3];
            for (int row = 0; row < h; row++) {
                System.arraycopy(data, ((y + row) * width + x) * 3, out, row * w * 3, w * 3);
            }
            return new Rgb(w, h, out);
        }
    }

    /**
     * The patches of one image.
     *
     * @param pixels {@code patches * 3 * 14 * 14} values, each patch by channel, row and column.
     * @param sizes the {@code {height, width}} in patches of the overview and of each tile.
     * @param rows the rows of the tile grid, 0 if the image is not sliced.
     * @param columns the columns of the tile grid, 0 if the image is not sliced.
     */
    record Patches(float[] pixels, int[][] sizes, int rows, int columns) {
        /** The number of tokens of the {@code i}-th overview or tile. */
        int tokens(int i) {
            return sizes[i][0] * sizes[i][1] / 4;
        }
    }

    private ImageProcessor() {}

    static Patches process(Rgb image) {
        int[] grid = grid(image.height(), image.width());
        List<Rgb> parts = new ArrayList<>();
        int[] size = bestSize(image.height(), image.width(), grid == null);
        parts.add(resize(image, size[1], size[0]));
        if (grid != null) {
            int rows = grid[0];
            int columns = grid[1];
            int width = ensureDivide(image.width(), columns);
            int height = ensureDivide(image.height(), rows);
            int[] tile = bestSize((double) height / rows, (double) width / columns, true);
            Rgb refined = resize(image, tile[1] * columns, tile[0] * rows);
            for (int r = 0; r < rows; r++) {
                for (int c = 0; c < columns; c++) {
                    parts.add(refined.crop(c * tile[1], r * tile[0], tile[1], tile[0]));
                }
            }
        }

        int[][] sizes = new int[parts.size()][];
        int patches = 0;
        for (int i = 0; i < sizes.length; i++) {
            sizes[i] = new int[] {parts.get(i).height() / PATCH, parts.get(i).width() / PATCH};
            patches += sizes[i][0] * sizes[i][1];
        }
        float[] pixels = new float[patches * 3 * PATCH * PATCH];
        int at = 0;
        for (Rgb part : parts) {
            at = patchify(part, pixels, at);
        }
        return new Patches(pixels, sizes, grid == null ? 0 : grid[0], grid == null ? 0 : grid[1]);
    }

    private static int patchify(Rgb image, float[] out, int at) {
        byte[] data = image.data();
        for (int top = 0; top < image.height(); top += PATCH) {
            for (int left = 0; left < image.width(); left += PATCH) {
                for (int channel = 0; channel < 3; channel++) {
                    for (int y = top; y < top + PATCH; y++) {
                        for (int x = left; x < left + PATCH; x++) {
                            int value = data[(y * image.width() + x) * 3 + channel] & 0xFF;
                            // Rescale to [0, 1], then mean 0.5 and std 0.5.
                            out[at++] = (value / 255.0f - 0.5f) / 0.5f;
                        }
                    }
                }
            }
        }
        return at;
    }

    /** Python's {@code round} rounds halves to even, as {@link Math#rint} does. */
    private static int ensureDivide(double length, int divisor) {
        return Math.max((int) Math.rint(length / divisor) * divisor, divisor);
    }

    /** The {@code {height, width}} of an overview or a tile. */
    static int[] bestSize(double height, double width, boolean upscale) {
        if (height * width > (double) SCALE * SCALE || upscale) {
            double aspect = width / height;
            int h = (int) (SCALE / Math.sqrt(aspect));
            int w = (int) (h * aspect);
            return new int[] {ensureDivide(h, FACTOR), ensureDivide(w, FACTOR)};
        }
        return new int[] {ensureDivide(height, FACTOR), ensureDivide(width, FACTOR)};
    }

    /** The {@code {rows, columns}} of the tiles, {@code null} if one tile would do. */
    static int[] grid(int height, int width) {
        double logRatio = Math.log((double) width / height);
        double ratio = (double) width * height / ((double) SCALE * SCALE);
        int multiple = (int) Math.min(Math.ceil(ratio), MAX_SLICES);
        if (multiple <= 1) {
            return null;
        }
        int[] best = {1, 1};
        double minError = Double.POSITIVE_INFINITY;
        for (int slices = multiple - 1; slices <= multiple + 1; slices++) {
            if (slices == 1 || slices > MAX_SLICES) {
                continue;
            }
            for (int rows = 1; rows <= slices; rows++) {
                if (slices % rows == 0) {
                    int columns = slices / rows;
                    double error = Math.abs(logRatio - Math.log((double) columns / rows));
                    if (error < minError) {
                        best = new int[] {rows, columns};
                        minError = error;
                    } else if (error == minError && rows > best[0]) {
                        best = new int[] {rows, columns};
                    }
                }
            }
        }
        return best;
    }

    /** The weights of one output sample: the first input sample and the fixed-point coefficients. */
    private record Filter(int[] start, int[][] weights, int precision) {}

    /** Keys' cubic convolution with a = -0.5, as Pillow and torchvision use when antialiasing. */
    private static double cubic(double x) {
        double a = -0.5;
        x = Math.abs(x);
        if (x < 1) {
            return ((a + 2) * x - (a + 3)) * x * x + 1;
        }
        return x < 2 ? (((x - 5) * x + 8) * x - 4) * a : 0;
    }

    private static Filter filter(int in, int out) {
        double scale = (double) in / out;
        double filterScale = Math.max(scale, 1.0);
        double support = 2.0 * filterScale;
        int[] start = new int[out];
        double[][] weights = new double[out][];
        double max = 0;
        for (int i = 0; i < out; i++) {
            double center = (i + 0.5) * scale;
            int min = Math.max((int) (center - support + 0.5), 0);
            int size = Math.min((int) (center + support + 0.5), in) - min;
            double[] w = new double[size];
            double sum = 0;
            for (int x = 0; x < size; x++) {
                w[x] = cubic((x + min - center + 0.5) / filterScale);
                sum += w[x];
            }
            for (int x = 0; x < size; x++) {
                w[x] /= sum;
                max = Math.max(max, w[x]);
            }
            start[i] = min;
            weights[i] = w;
        }
        // The most bits that keep the largest weight within 16 bits.
        int precision = 0;
        while (precision < 22 && (int) (0.5 + max * (1 << (precision + 1))) < (1 << 15)) {
            precision++;
        }
        int[][] fixed = new int[out][];
        for (int i = 0; i < out; i++) {
            fixed[i] = new int[weights[i].length];
            for (int x = 0; x < fixed[i].length; x++) {
                double w = weights[i][x] * (1 << precision);
                fixed[i][x] = (int) (w < 0 ? w - 0.5 : w + 0.5);
            }
        }
        return new Filter(start, fixed, precision);
    }

    /** Resizes along the width, then along the height. */
    static Rgb resize(Rgb image, int width, int height) {
        Rgb result = image;
        if (width != result.width()) {
            result = resample(result, filter(result.width(), width), width, result.height(), 3, result.width() * 3);
        }
        if (height != result.height()) {
            result = resample(result, filter(result.height(), height), result.width(), height, result.width() * 3, 3);
        }
        return result;
    }

    /**
     * Resamples one axis. {@code step} is the distance of neighbours along it in
     * the input, {@code across} the distance of neighbouring lines.
     */
    private static Rgb resample(Rgb in, Filter filter, int width, int height, int step, int across) {
        boolean horizontal = step == 3;
        byte[] src = in.data();
        byte[] dst = new byte[width * height * 3];
        int half = 1 << (filter.precision() - 1);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int i = horizontal ? x : y;
                int line = horizontal ? y : x;
                int[] weights = filter.weights()[i];
                int offset = line * across + filter.start()[i] * step;
                for (int c = 0; c < 3; c++) {
                    int sum = half;
                    for (int k = 0; k < weights.length; k++) {
                        sum += (src[offset + k * step + c] & 0xFF) * weights[k];
                    }
                    dst[(y * width + x) * 3 + c] = (byte) Math.clamp(sum >> filter.precision(), 0, 255);
                }
            }
        }
        return new Rgb(width, height, dst);
    }

    /** Decodes a PNG, JPEG, GIF or BMP file and turns it upright by its EXIF orientation. */
    static Rgb decode(byte[] bytes) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                throw new IOException("Unsupported image format; send PNG, JPEG, GIF or BMP");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_PIXELS) {
                    throw new IOException("Image of " + pixels + " pixels exceeds the limit of " + MAX_PIXELS);
                }
                BufferedImage image = reader.read(0);
                int ratio = Math.max(image.getWidth(), image.getHeight()) / Math.min(image.getWidth(), image.getHeight());
                if (ratio > 200) {
                    throw new IOException("Image aspect ratio exceeds 200");
                }
                return orient(toRgb(image), orientation(bytes));
            } finally {
                reader.dispose();
            }
        }
    }

    /** The stored samples as RGB; transparency is dropped, not blended, as Pillow does. */
    private static Rgb toRgb(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        byte[] data = new byte[width * height * 3];
        boolean gray = !(image.getColorModel() instanceof IndexColorModel)
                && image.getColorModel().getColorSpace().getType() == ColorSpace.TYPE_GRAY;
        if (gray) {
            // getRGB would treat the gray samples as linear light and brighten them.
            Raster raster = image.getRaster();
            int shift = Math.max(raster.getSampleModel().getSampleSize(0) - 8, 0);
            int max = (1 << Math.min(raster.getSampleModel().getSampleSize(0), 8)) - 1;
            for (int y = 0, at = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    byte value = (byte) ((raster.getSample(x, y, 0) >> shift) * 255 / max);
                    data[at++] = value;
                    data[at++] = value;
                    data[at++] = value;
                }
            }
        } else {
            int[] row = new int[width];
            for (int y = 0, at = 0; y < height; y++) {
                image.getRGB(0, y, width, 1, row, 0, width);
                for (int rgb : row) {
                    data[at++] = (byte) (rgb >> 16);
                    data[at++] = (byte) (rgb >> 8);
                    data[at++] = (byte) rgb;
                }
            }
        }
        return new Rgb(width, height, data);
    }

    /** Returns the EXIF orientation (1 to 8) of a JPEG file, 1 if it has none. */
    static int orientation(byte[] b) {
        if (b.length < 4 || (b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8) {
            return 1;
        }
        int at = 2;
        while (at + 4 <= b.length && (b[at] & 0xFF) == 0xFF) {
            int marker = b[at + 1] & 0xFF;
            int length = (b[at + 2] & 0xFF) << 8 | (b[at + 3] & 0xFF);
            if (marker == 0xDA || length < 2) {
                break;
            }
            int end = Math.min(at + 2 + length, b.length);
            if (marker == 0xE1 && at + 18 <= end && new String(b, at + 4, 4).equals("Exif")) {
                int tiff = at + 10;
                boolean little = b[tiff] == 'I';
                long ifd = tiff + number(b, tiff + 4, 4, little);
                if (ifd < tiff || ifd + 2 > end) {
                    return 1;
                }
                int entries = (int) number(b, (int) ifd, 2, little);
                for (int i = 0; i < entries; i++) {
                    int entry = (int) ifd + 2 + i * 12;
                    if (entry + 12 > end) {
                        break;
                    }
                    if (number(b, entry, 2, little) == 0x0112) {
                        int value = (int) number(b, entry + 8, 2, little);
                        return value >= 1 && value <= 8 ? value : 1;
                    }
                }
                return 1;
            }
            at += 2 + length;
        }
        return 1;
    }

    private static long number(byte[] b, int at, int size, boolean little) {
        long value = 0;
        for (int i = 0; i < size; i++) {
            value |= (long) (b[at + i] & 0xFF) << 8 * (little ? i : size - 1 - i);
        }
        return value;
    }

    /** Applies an EXIF orientation. */
    static Rgb orient(Rgb image, int orientation) {
        if (orientation <= 1 || orientation > 8) {
            return image;
        }
        int w = image.width();
        int h = image.height();
        boolean turned = orientation >= 5;
        int width = turned ? h : w;
        int height = turned ? w : h;
        byte[] out = new byte[width * height * 3];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int sx = switch (orientation) {
                    case 2, 3 -> w - 1 - x;
                    case 4 -> x;
                    case 5, 6 -> y;
                    default -> w - 1 - y;
                };
                int sy = switch (orientation) {
                    case 2 -> y;
                    case 3, 4 -> h - 1 - y;
                    case 5, 8 -> x;
                    default -> h - 1 - x;
                };
                System.arraycopy(image.data(), (sy * w + sx) * 3, out, (y * width + x) * 3, 3);
            }
        }
        return new Rgb(width, height, out);
    }
}
