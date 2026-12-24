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
import smile.vision.yolo.backend.RawTensor;
import smile.vision.yolo.preprocess.LetterboxTransform;
import smile.vision.yolo.result.BoundingBox;
import smile.vision.yolo.result.InferenceTiming;
import smile.vision.yolo.result.InstanceMask;
import smile.vision.yolo.result.Segmentation;
import smile.vision.yolo.result.SegmentationResult;

/** Decodes the outputs into {@link SegmentationResult}. */
public final class SegmentPostprocessor extends BoxPostprocessor implements TaskPostprocessor<SegmentationResult> {
    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public SegmentPostprocessor(YoloMetadata metadata, YoloConfig config) {
        super(metadata, config);
    }

    @Override
    public SegmentationResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        RawTensor protos = outputs.get(1);
        int count = (int) protos.shape()[1], height = (int) protos.shape()[2], width = (int) protos.shape()[3];
        int offset = index * protos.sizePerImage();
        var segmentations = new ArrayList<Segmentation>();
        for (float[] row : candidates(outputs, index, count)) {
            float[] logits = new float[width * height];
            for (int m = 0; m < count; m++) {
                float c = row[6 + m];
                int plane = offset + m * width * height;
                for (int i = 0; i < logits.length; i++) logits[i] += c * protos.data()[plane + i];
            }
            int id = (int) row[5];
            BoundingBox box = toImage(row, transform);
            segmentations.add(new Segmentation(box, id, metadata.label(id), row[4],
                    new InstanceMask(width, height, logits, transform, box, config.maskThreshold())));
        }
        return new SegmentationResult(transform.imageWidth(), transform.imageHeight(), segmentations, timing);
    }
}
