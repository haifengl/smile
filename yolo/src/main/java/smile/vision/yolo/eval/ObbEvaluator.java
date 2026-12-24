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
import smile.vision.yolo.result.*;

/** Average precision of rotated boxes, by the exact overlap of their polygons. */
public final class ObbEvaluator implements YoloEvaluator<ObbResult, List<GroundTruth.Oriented>, DetectionMetrics> {
    private final AveragePrecisionMatcher matcher = new AveragePrecisionMatcher();

    /** Creates an empty evaluator. */
    public ObbEvaluator() {
    }

    @Override
    public void add(ObbResult prediction, List<GroundTruth.Oriented> truth) {
        var p = prediction.detections();
        int[] classes = new int[p.size()];
        float[] scores = new float[p.size()];
        for (int i = 0; i < p.size(); i++) {
            classes[i] = p.get(i).classId();
            scores[i] = p.get(i).confidence();
        }
        matcher.add(classes, scores, truth.stream().mapToInt(GroundTruth.Oriented::classId).toArray(),
                (i, j) -> smile.vision.yolo.postprocess.RotatedIou.of(p.get(i).box(), truth.get(j).box()));
    }

    @Override
    public DetectionMetrics compute() {
        return matcher.compute();
    }

    @Override
    public void reset() {
        matcher.reset();
    }
}
