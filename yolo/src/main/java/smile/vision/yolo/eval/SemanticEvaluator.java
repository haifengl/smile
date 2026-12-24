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

import java.util.Arrays;
import smile.vision.yolo.result.SemanticResult;

/** Pixel accuracy and intersection over union. The ground truth is the class of every pixel. */
public final class SemanticEvaluator implements YoloEvaluator<SemanticResult, int[], SemanticEvaluator.Metrics> {
    /**
     * The metrics.
     * @param pixelAccuracy the fraction of pixels with the right class.
     * @param meanIoU the mean IoU over the classes that occur.
     * @param frequencyWeightedIoU the IoU weighted by the pixels of each class.
     * @param perClassIoU the IoU of each class, NaN if it occurs nowhere.
     */
    public record Metrics(double pixelAccuracy, double meanIoU, double frequencyWeightedIoU, double[] perClassIoU) {
    }

    private final int ignore;
    private final long[][] confusion;

    /**
     * Constructor.
     * @param classes the number of classes.
     * @param ignore the ground truth value of unlabeled pixels, often 255.
     */
    public SemanticEvaluator(int classes, int ignore) {
        confusion = new long[classes][classes];
        this.ignore = ignore;
    }

    @Override
    public void add(SemanticResult prediction, int[] truth) {
        int[] map = prediction.classMap();
        if (map.length != truth.length) throw new IllegalArgumentException("The maps differ in size");
        for (int i = 0; i < map.length; i++) {
            if (truth[i] != ignore) confusion[truth[i]][map[i]]++;
        }
    }

    @Override
    public Metrics compute() {
        int n = confusion.length;
        long[] predicted = new long[n], actual = new long[n];
        long total = 0, right = 0;
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                actual[i] += confusion[i][j];
                predicted[j] += confusion[i][j];
                total += confusion[i][j];
            }
            right += confusion[i][i];
        }
        double[] iou = new double[n];
        double sum = 0, weighted = 0;
        int present = 0;
        for (int c = 0; c < n; c++) {
            long union = actual[c] + predicted[c] - confusion[c][c];
            iou[c] = union == 0 ? Double.NaN : (double) confusion[c][c] / union;
            if (union > 0) {
                sum += iou[c];
                weighted += iou[c] * actual[c];
                present++;
            }
        }
        if (total == 0) return new Metrics(0, 0, 0, iou);
        return new Metrics((double) right / total, sum / present, weighted / total, iou);
    }

    @Override
    public void reset() {
        for (long[] row : confusion) Arrays.fill(row, 0);
    }
}
