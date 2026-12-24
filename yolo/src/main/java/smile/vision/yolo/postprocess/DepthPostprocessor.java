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
import smile.vision.yolo.preprocess.Resampler;
import smile.vision.yolo.result.DepthResult;
import smile.vision.yolo.result.DepthSpace;
import smile.vision.yolo.result.InferenceTiming;

/** Decodes the outputs into {@link DepthResult}. */
public final class DepthPostprocessor implements TaskPostprocessor<DepthResult> {
    private final YoloMetadata metadata;
    private final YoloConfig config;

    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public DepthPostprocessor(YoloMetadata metadata, YoloConfig config) {
        this.metadata = metadata;
        this.config = config;
    }

    @Override
    public DepthResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        RawTensor t = outputs.get(0);
        long[] shape = t.shape();
        int height = (int) shape[shape.length - 2], width = (int) shape[shape.length - 1];
        int offset = index * t.sizePerImage();
        float[] map = java.util.Arrays.copyOfRange(t.data(), offset, offset + width * height);
        DepthSpace space = metadata.depthSpace();
        if (space == DepthSpace.LOG_DEPTH) {
            for (int i = 0; i < map.length; i++) map[i] = (float) Math.exp(Math.min(map[i], 30));
            space = DepthSpace.LINEAR;
        }
        // The input is the whole image, so the map covers it entirely.
        int w = transform.imageWidth(), h = transform.imageHeight();
        float[] depth = Resampler.bilinear(map, width, height, w, h, false);
        float min = Float.POSITIVE_INFINITY, max = Float.NEGATIVE_INFINITY;
        for (float v : depth) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        return new DepthResult(w, h, depth, min, max, space, timing);
    }
}
