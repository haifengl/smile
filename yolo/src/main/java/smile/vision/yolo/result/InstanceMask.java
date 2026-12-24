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

import smile.vision.yolo.preprocess.LetterboxTransform;
import smile.vision.yolo.preprocess.Resampler;

/**
 * The pixels of one object, kept at the resolution of the mask prototypes and
 * materialized at image resolution on demand.
 *
 * @param width the width of the low resolution mask.
 * @param height the height of the low resolution mask.
 * @param logits the log-odds that a pixel belongs to the object, in row-major order.
 * @param transform how the image was placed in the network input.
 * @param box the box of the object, outside of which no pixel belongs to it.
 * @param threshold the probability above which a pixel belongs to the object.
 */
public record InstanceMask(int width, int height, float[] logits, LetterboxTransform transform,
                           BoundingBox box, float threshold) {
    /**
     * Returns the mask at image resolution.
     * @return one value per image pixel in row-major order.
     */
    public boolean[] toFullMask() {
        float[] full = fullLogits();
        float cut = (float) Math.log(threshold / (1 - threshold));
        int w = transform.imageWidth(), h = transform.imageHeight();
        boolean[] mask = new boolean[w * h];
        for (int y = (int) Math.ceil(box.y1()); y < Math.min(h, box.y2()); y++) {
            for (int x = (int) Math.ceil(box.x1()); x < Math.min(w, box.x2()); x++) {
                mask[y * w + x] = full[y * w + x] > cut;
            }
        }
        return mask;
    }

    /**
     * Returns the probability of every image pixel, ignoring the box.
     * @return the probabilities in row-major order.
     */
    public float[] toFullProbabilities() {
        float[] full = fullLogits();
        for (int i = 0; i < full.length; i++) full[i] = (float) (1 / (1 + Math.exp(-full[i])));
        return full;
    }

    /** Removes the padding and resizes to the image. */
    private float[] fullLogits() {
        int[] region = transform.region(width, height);
        return Resampler.bilinear(logits, width, region[0], region[1], region[2], region[3],
                transform.imageWidth(), transform.imageHeight(), false);
    }
}
