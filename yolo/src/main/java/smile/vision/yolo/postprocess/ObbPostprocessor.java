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
import smile.vision.yolo.result.ObbDetection;
import smile.vision.yolo.result.ObbResult;
import smile.vision.yolo.result.OrientedBox;

/** Decodes the outputs into {@link ObbResult}. */
public final class ObbPostprocessor extends BoxPostprocessor implements TaskPostprocessor<ObbResult> {
    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public ObbPostprocessor(YoloMetadata metadata, YoloConfig config) {
        super(metadata, config);
    }

    @Override
    boolean rotated() {
        return true;
    }

    @Override
    public ObbResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        var detections = new ArrayList<ObbDetection>();
        // A letterbox scales both axes alike, which keeps angles.
        double scale = transform.scaleX();
        for (float[] row : candidates(outputs, index, 1)) {
            var box = new OrientedBox((float) ((row[0] - transform.padLeft()) / scale),
                    (float) ((row[1] - transform.padTop()) / scale),
                    (float) (row[2] / scale), (float) (row[3] / scale), row[6]);
            int id = (int) row[5];
            detections.add(new ObbDetection(box, id, metadata.label(id), row[4]));
        }
        return new ObbResult(transform.imageWidth(), transform.imageHeight(), detections, timing);
    }
}
