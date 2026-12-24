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
 * How an image was placed in the network input: scaled and shifted by the
 * padding.
 *
 * @param imageWidth the width of the image.
 * @param imageHeight the height of the image.
 * @param inputWidth the width of the network input.
 * @param inputHeight the height of the network input.
 * @param scaleX the input pixels per image pixel horizontally.
 * @param scaleY the input pixels per image pixel vertically.
 * @param padLeft the padding on the left, in input pixels.
 * @param padTop the padding on the top, in input pixels.
 */
public record LetterboxTransform(int imageWidth, int imageHeight, int inputWidth, int inputHeight,
                                 double scaleX, double scaleY, int padLeft, int padTop) {
    /**
     * Returns the placement of an image that keeps its aspect ratio and is centered.
     *
     * @param imageWidth the width of the image.
     * @param imageHeight the height of the image.
     * @param inputWidth the width of the network input.
     * @param inputHeight the height of the network input.
     * @return the transform.
     */
    public static LetterboxTransform of(int imageWidth, int imageHeight, int inputWidth, int inputHeight) {
        if (imageWidth <= 0 || imageHeight <= 0 || inputWidth <= 0 || inputHeight <= 0) {
            throw new IllegalArgumentException("Sizes must be positive");
        }
        double scale = Math.min((double) inputHeight / imageHeight, (double) inputWidth / imageWidth);
        double dw = (inputWidth - Math.rint(imageWidth * scale)) / 2;
        double dh = (inputHeight - Math.rint(imageHeight * scale)) / 2;
        return new LetterboxTransform(imageWidth, imageHeight, inputWidth, inputHeight, scale, scale,
                (int) Math.rint(dw - 0.1), (int) Math.rint(dh - 0.1));
    }

    /**
     * Returns the width of the scaled image.
     * @return the width in input pixels.
     */
    public int resizedWidth() {
        return Math.max(1, (int) Math.rint(imageWidth * scaleX));
    }

    /**
     * Returns the height of the scaled image.
     * @return the height in input pixels.
     */
    public int resizedHeight() {
        return Math.max(1, (int) Math.rint(imageHeight * scaleY));
    }

    /**
     * Maps a column of the network input to the image, clipped to it.
     * @param x the column in the input.
     * @return the column in the image.
     */
    public float toImageX(double x) {
        return (float) Math.clamp((x - padLeft) / scaleX, 0, imageWidth);
    }

    /**
     * Maps a row of the network input to the image, clipped to it.
     * @param y the row in the input.
     * @return the row in the image.
     */
    public float toImageY(double y) {
        return (float) Math.clamp((y - padTop) / scaleY, 0, imageHeight);
    }

    /**
     * Returns the part of an output map of the network that covers the image,
     * without the padding.
     *
     * @param width the width of the map, which spans the whole network input.
     * @param height the height of the map.
     * @return {x, y, width, height} in map cells.
     */
    public int[] region(int width, int height) {
        double gain = Math.min((double) height / imageHeight, (double) width / imageWidth);
        double dw = (width - imageWidth * gain) / 2;
        double dh = (height - imageHeight * gain) / 2;
        int left = Math.max(0, (int) Math.rint(dw - 0.1));
        int top = Math.max(0, (int) Math.rint(dh - 0.1));
        int right = Math.min(width, width - (int) Math.rint(dw + 0.1));
        int bottom = Math.min(height, height - (int) Math.rint(dh + 0.1));
        return new int[] {left, top, Math.max(1, right - left), Math.max(1, bottom - top)};
    }
}
