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
import java.util.Arrays;
import java.util.Comparator;
import java.util.stream.IntStream;
import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.backend.RawTensor;
import smile.vision.yolo.preprocess.LetterboxTransform;
import smile.vision.yolo.result.Classification;
import smile.vision.yolo.result.ClassificationResult;
import smile.vision.yolo.result.InferenceTiming;

/** Decodes the outputs into {@link ClassificationResult}. */
public final class ClassifyPostprocessor implements TaskPostprocessor<ClassificationResult> {
    private final YoloMetadata metadata;
    private final YoloConfig config;

    /**
     * Constructor.
     * @param metadata the model.
     * @param config the options.
     */
    public ClassifyPostprocessor(YoloMetadata metadata, YoloConfig config) {
        this.metadata = metadata;
        this.config = config;
    }

    @Override
    public ClassificationResult decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing) {
        RawTensor t = outputs.get(0);
        int size = t.sizePerImage();
        float[] p = Arrays.copyOfRange(t.data(), index * size, (index + 1) * size);
        double sum = 0, min = 0;
        for (float v : p) {
            sum += v;
            min = Math.min(min, v);
        }
        // Exports usually end with softmax; apply it only to logits.
        if (min < 0 || Math.abs(sum - 1) > 1e-3) {
            double max = Double.NEGATIVE_INFINITY, total = 0;
            for (float v : p) max = Math.max(max, v);
            for (float v : p) total += Math.exp(v - max);
            for (int i = 0; i < p.length; i++) p[i] = (float) (Math.exp(p[i] - max) / total);
        }
        var top = new ArrayList<Classification>();
        IntStream.range(0, p.length).boxed()
                .sorted(Comparator.comparingDouble(i -> -p[i]))
                .limit(config.topK())
                .forEach(i -> top.add(new Classification(i, metadata.label(i), p[i])));
        return new ClassificationResult(transform.imageWidth(), transform.imageHeight(), top, p, timing);
    }
}
