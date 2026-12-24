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
import smile.vision.yolo.result.ClassificationResult;

/** Accuracy, macro F1 and the confusion matrix of a classifier. The ground truth is the class id. */
public final class ClassificationEvaluator
        implements YoloEvaluator<ClassificationResult, Integer, ClassificationEvaluator.Metrics> {
    /**
     * The metrics.
     * @param top1 the fraction of images whose most probable class is right.
     * @param top5 the fraction whose class is among the five most probable.
     * @param macroF1 the mean F1 over the classes that occur.
     * @param confusion the counts by true class (row) and predicted class (column).
     */
    public record Metrics(double top1, double top5, double macroF1, int[][] confusion) {
    }

    private int[][] confusion;
    private int images, first, five;

    /** Creates an empty evaluator. */
    public ClassificationEvaluator() {
    }

    @Override
    public void add(ClassificationResult prediction, Integer truth) {
        float[] p = prediction.probabilities();
        if (truth < 0 || truth >= p.length) throw new IllegalArgumentException("No class " + truth);
        if (confusion == null) confusion = new int[p.length][p.length];
        int above = 0, best = 0;
        for (int i = 0; i < p.length; i++) {
            if (p[i] > p[truth]) above++;
            if (p[i] > p[best]) best = i;
        }
        images++;
        if (above == 0) first++;
        if (above < 5) five++;
        confusion[truth][best]++;
    }

    @Override
    public Metrics compute() {
        if (images == 0) return new Metrics(0, 0, 0, new int[0][0]);
        int n = confusion.length, present = 0;
        long[] predicted = new long[n], actual = new long[n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                actual[i] += confusion[i][j];
                predicted[j] += confusion[i][j];
            }
        }
        double f1 = 0;
        for (int c = 0; c < n; c++) {
            if (actual[c] == 0) continue;
            present++;
            f1 += 2.0 * confusion[c][c] / (actual[c] + predicted[c]);
        }
        int[][] copy = Arrays.stream(confusion).map(int[]::clone).toArray(int[][]::new);
        return new Metrics((double) first / images, (double) five / images, f1 / present, copy);
    }

    @Override
    public void reset() {
        confusion = null;
        images = first = five = 0;
    }
}
