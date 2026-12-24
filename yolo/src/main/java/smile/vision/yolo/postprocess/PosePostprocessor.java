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
package smile.vision.yolo.postprocess;

import java.util.ArrayList;
import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.preprocess.LetterboxTransform;
import smile.vision.yolo.result.InferenceTiming;
import smile.vision.yolo.result.Keypoint;
import smile.vision.yolo.result.Pose;
import smile.vision.yolo.result.PoseResult;

/** Decodes the outputs into {@link PoseResult}. */
public final class PosePostprocessor extends BoxPostprocessor implements TaskPostprocessor<PoseResult> {
    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public PosePostprocessor(YoloMetadata metadata, YoloConfig config) {
        super(metadata, config);
    }

    @Override
    public PoseResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        int count = metadata.numKeypoints(), dims = metadata.keypointDims();
        var poses = new ArrayList<Pose>();
        for (float[] row : candidates(outputs, index, count * dims)) {
            var keypoints = new ArrayList<Keypoint>(count);
            for (int k = 0; k < count; k++) {
                int at = 6 + k * dims;
                keypoints.add(new Keypoint(transform.toImageX(row[at]), transform.toImageY(row[at + 1]),
                        dims == 3 ? row[at + 2] : 1));
            }
            int id = (int) row[5];
            poses.add(new Pose(toImage(row, transform), id, metadata.label(id), row[4], keypoints));
        }
        return new PoseResult(transform.imageWidth(), transform.imageHeight(), poses, timing);
    }
}
