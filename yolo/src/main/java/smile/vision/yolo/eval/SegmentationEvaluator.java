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

/** Average precision of instance masks, by the overlap of their pixels. */
public final class SegmentationEvaluator implements YoloEvaluator<SegmentationResult, List<GroundTruth.Mask>, DetectionMetrics> {
    private final AveragePrecisionMatcher matcher = new AveragePrecisionMatcher();

    /** Creates an empty evaluator. */
    public SegmentationEvaluator() {
    }

    @Override
    public void add(SegmentationResult prediction, List<GroundTruth.Mask> truth) {
        var p = prediction.segmentations();
        int[] classes = new int[p.size()];
        float[] scores = new float[p.size()];
        for (int i = 0; i < p.size(); i++) {
            classes[i] = p.get(i).classId();
            scores[i] = p.get(i).confidence();
        }
        boolean[][] masks = p.stream().map(s -> s.mask().toFullMask()).toArray(boolean[][]::new);
        matcher.add(classes, scores, truth.stream().mapToInt(GroundTruth.Mask::classId).toArray(),
                (i, j) -> iou(masks[i], truth.get(j).mask()));
    }

    private static double iou(boolean[] a, boolean[] b) {
        if (a.length != b.length) throw new IllegalArgumentException("The masks differ in size");
        int both = 0, either = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] && b[i]) both++;
            if (a[i] || b[i]) either++;
        }
        return either == 0 ? 0 : (double) both / either;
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
