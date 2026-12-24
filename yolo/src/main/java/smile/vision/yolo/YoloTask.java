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
package smile.vision.yolo;

/** The vision task of a YOLO model. */
public enum YoloTask {
    /** Object detection. */
    DETECT,
    /** Instance segmentation. */
    SEGMENT,
    /** Image classification. */
    CLASSIFY,
    /** Keypoint (pose) estimation. */
    POSE,
    /** Oriented bounding boxes. */
    OBB,
    /** Semantic segmentation. */
    SEMANTIC,
    /** Monocular depth estimation. */
    DEPTH
}
