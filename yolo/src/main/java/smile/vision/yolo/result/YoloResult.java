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

/** The output of a YOLO model for one image. Coordinates are in pixels of that image. */
public sealed interface YoloResult
        permits DetectionResult, SegmentationResult, ClassificationResult, PoseResult,
                ObbResult, SemanticResult, DepthResult {
    /**
     * Returns the image width.
     * @return the width.
     */
    int imageWidth();
    /**
     * Returns the image height.
     * @return the height.
     */
    int imageHeight();
    /**
     * Returns the time spent.
     * @return the timing.
     */
    InferenceTiming timing();
}
