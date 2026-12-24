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

import java.util.List;

/**
 * The network input of a batch of images.
 *
 * @param data the pixels in NCHW order, RGB, in [0, 1].
 * @param shape {batch, 3, height, width}.
 * @param transforms how each image was placed in the input.
 */
public record PreprocessedBatch(float[] data, long[] shape, List<LetterboxTransform> transforms) {
    /**
     * Returns the number of images.
     * @return the batch size.
     */
    public int size() {
        return transforms.size();
    }
}
