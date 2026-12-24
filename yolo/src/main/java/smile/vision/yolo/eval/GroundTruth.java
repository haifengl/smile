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

import java.util.List;
import smile.vision.yolo.result.BoundingBox;
import smile.vision.yolo.result.Keypoint;
import smile.vision.yolo.result.OrientedBox;

/** The annotations of one image. */
public final class GroundTruth {
    private GroundTruth() {
    }

    /**
     * An object.
     * @param box the box.
     * @param classId the class.
     */
    public record Box(BoundingBox box, int classId) {
    }

    /**
     * A segmented object.
     * @param mask one value per image pixel in row-major order.
     * @param classId the class.
     */
    public record Mask(boolean[] mask, int classId) {
    }

    /**
     * A person or other object with keypoints.
     * @param box the box.
     * @param classId the class.
     * @param keypoints the keypoints; a confidence of 0 marks one that is not annotated.
     * @param area the area of the object, by which keypoint distances are scaled.
     */
    public record Pose(BoundingBox box, int classId, List<Keypoint> keypoints, float area) {
    }

    /**
     * A rotated object.
     * @param box the box.
     * @param classId the class.
     */
    public record Oriented(OrientedBox box, int classId) {
    }
}
