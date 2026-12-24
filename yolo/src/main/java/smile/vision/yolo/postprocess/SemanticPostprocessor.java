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

import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.backend.RawTensor;
import smile.vision.yolo.preprocess.LetterboxTransform;
import smile.vision.yolo.result.InferenceTiming;
import smile.vision.yolo.result.SemanticResult;

/** Decodes the outputs into {@link SemanticResult}. */
public final class SemanticPostprocessor implements TaskPostprocessor<SemanticResult> {
    private final YoloMetadata metadata;
    private final YoloConfig config;

    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public SemanticPostprocessor(YoloMetadata metadata, YoloConfig config) {
        this.metadata = metadata;
        this.config = config;
    }

    @Override
    public SemanticResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        RawTensor t = outputs.get(0);
        long[] shape = t.shape();
        int height = (int) shape[shape.length - 2], width = (int) shape[shape.length - 1];
        int offset = index * t.sizePerImage();
        // Either a map of class ids, or one plane of logits per class.
        int classes = shape.length == 4 ? (int) shape[1] : 1;
        int[] map = new int[width * height];
        for (int i = 0; i < map.length; i++) {
            if (classes == 1) {
                map[i] = (int) t.data()[offset + i];
            } else {
                for (int c = 1; c < classes; c++) {
                    if (t.data()[offset + c * map.length + i] > t.data()[offset + map[i] * map.length + i]) map[i] = c;
                }
            }
        }
        int[] region = transform.region(width, height);
        int w = transform.imageWidth(), h = transform.imageHeight();
        int[] classMap = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = region[1] + (int) ((long) y * region[3] / h);
            for (int x = 0; x < w; x++) {
                classMap[y * w + x] = map[row * width + region[0] + (int) ((long) x * region[2] / w)];
            }
        }
        return new SemanticResult(w, h, classMap, timing);
    }
}
