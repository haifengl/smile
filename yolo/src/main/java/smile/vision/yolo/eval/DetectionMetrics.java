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

import java.util.Map;

/**
 * Average precision as COCO computes it: at 101 recall points, without its
 * object size ranges and crowd annotations.
 *
 * @param map50 the mean over classes of the average precision at IoU 0.5.
 * @param map75 the mean average precision at IoU 0.75.
 * @param map5095 the mean over the IoU thresholds 0.5, 0.55, ..., 0.95.
 * @param precision the precision at IoU 0.5 and the score threshold of best F1.
 * @param recall the recall at the same point.
 * @param f1 the best F1 score over all classes.
 * @param perClassAp the average precision (0.5 to 0.95) of each class with ground truth.
 */
public record DetectionMetrics(double map50, double map75, double map5095,
                               double precision, double recall, double f1,
                               Map<Integer, Double> perClassAp) {
}
