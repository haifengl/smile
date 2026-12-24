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

/** Average precision of poses by object keypoint similarity (OKS). */
public final class PoseEvaluator implements YoloEvaluator<PoseResult, List<GroundTruth.Pose>, DetectionMetrics> {
    /** The per-keypoint spread of the 17 COCO person keypoints. */
    private static final double[] COCO_SIGMAS = {.026, .025, .025, .035, .035, .079, .079, .072, .072,
            .062, .062, .107, .107, .087, .087, .089, .089};
    private final AveragePrecisionMatcher matcher = new AveragePrecisionMatcher();
    private final double[] sigmas;

    /** Evaluates the 17 COCO keypoints. */
    public PoseEvaluator() {
        this(COCO_SIGMAS);
    }

    /**
     * Evaluates other keypoints.
     * @param sigmas the spread of each keypoint.
     */
    public PoseEvaluator(double[] sigmas) {
        this.sigmas = sigmas.clone();
    }

    @Override
    public void add(PoseResult prediction, List<GroundTruth.Pose> truth) {
        var p = prediction.poses();
        int[] classes = new int[p.size()];
        float[] scores = new float[p.size()];
        for (int i = 0; i < p.size(); i++) {
            classes[i] = p.get(i).classId();
            scores[i] = p.get(i).confidence();
        }
        matcher.add(classes, scores, truth.stream().mapToInt(GroundTruth.Pose::classId).toArray(),
                (i, j) -> oks(p.get(i).keypoints(), truth.get(j)));
    }

    private double oks(List<Keypoint> predicted, GroundTruth.Pose truth) {
        if (predicted.size() != sigmas.length || truth.keypoints().size() != sigmas.length) {
            throw new IllegalArgumentException("Expected " + sigmas.length + " keypoints");
        }
        double sum = 0;
        int visible = 0;
        for (int k = 0; k < sigmas.length; k++) {
            Keypoint t = truth.keypoints().get(k), q = predicted.get(k);
            if (t.confidence() <= 0) continue;
            double dx = q.x() - t.x(), dy = q.y() - t.y();
            double spread = 2 * sigmas[k];
            sum += Math.exp(-(dx * dx + dy * dy) / (spread * spread * 2 * (truth.area() + Math.ulp(1.0))));
            visible++;
        }
        return visible == 0 ? 0 : sum / visible;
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
