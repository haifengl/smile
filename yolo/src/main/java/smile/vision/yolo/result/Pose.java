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

import java.util.List;

/**
 * A detected object with its keypoints.
 *
 * @param box the box.
 * @param classId the class id.
 * @param label the class name.
 * @param confidence the score.
 * @param keypoints the keypoints.
 */
public record Pose(BoundingBox box, int classId, String label, float confidence, List<Keypoint> keypoints) {
}
