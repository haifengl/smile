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
import smile.vision.yolo.result.Detection;
import smile.vision.yolo.result.DetectionResult;
import smile.vision.yolo.result.InferenceTiming;

/** Decodes the outputs into {@link DetectionResult}. */
public final class DetectPostprocessor extends BoxPostprocessor implements TaskPostprocessor<DetectionResult> {
    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public DetectPostprocessor(YoloMetadata metadata, YoloConfig config) {
        super(metadata, config);
    }

    @Override
    public DetectionResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        var detections = new ArrayList<Detection>();
        for (float[] row : candidates(outputs, index, 0)) {
            int id = (int) row[5];
            detections.add(new Detection(toImage(row, transform), id, metadata.label(id), row[4]));
        }
        return new DetectionResult(transform.imageWidth(), transform.imageHeight(), detections, timing);
    }
}
