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
package smile.vision.yolo.eval;

import smile.vision.yolo.result.YoloResult;

/**
 * Accumulates results image by image.
 *
 * @param <R> the result type.
 * @param <G> the ground truth of one image.
 * @param <M> the metrics.
 */
public interface YoloEvaluator<R extends YoloResult, G, M> {
    /**
     * Adds one image.
     * @param prediction the result.
     * @param truth the annotations.
     */
    void add(R prediction, G truth);

    /**
     * Returns the metrics of the images added so far.
     * @return the metrics.
     */
    M compute();

    /** Discards all images. */
    void reset();
}
