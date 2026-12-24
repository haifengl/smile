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

import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.preprocess.LetterboxTransform;
import smile.vision.yolo.result.InferenceTiming;
import smile.vision.yolo.result.YoloResult;
import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;

/**
 * Turns network outputs into results.
 * @param <R> the result type.
 */
public interface TaskPostprocessor<R extends YoloResult> {
    /**
     * Decodes the outputs of one image.
     *
     * @param outputs the outputs of the batch.
     * @param index the image in the batch.
     * @param transform how the image was placed in the input.
     * @param timing the time to report.
     * @return the result.
     */
    R decode(RawOutputs outputs, int index, LetterboxTransform transform, InferenceTiming timing);
}
