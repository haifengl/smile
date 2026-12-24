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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Matches predictions with annotations by class, greedily by descending score,
 * at ten overlap thresholds, and integrates the precision-recall curves. The
 * overlap may be of boxes, masks, rotated boxes or keypoints.
 */
final class AveragePrecisionMatcher {
    private static final int THRESHOLDS = 10;
    /** COCO counts at most this many predictions of a class per image. */
    private static final int MAX_DETECTIONS = 100;

    /** A prediction and whether it matched at each threshold. */
    private record Scored(float score, boolean[] matched) {
    }

    private final Map<Integer, List<Scored>> predictions = new TreeMap<>();
    private final Map<Integer, Integer> truths = new TreeMap<>();

    interface Overlap {
        double of(int prediction, int truth);
    }

    void add(int[] predictedClasses, float[] scores, int[] trueClasses, Overlap overlap) {
        for (int c : trueClasses) truths.merge(c, 1, Integer::sum);
        var order = new ArrayList<Integer>();
        for (int i = 0; i < scores.length; i++) order.add(i);
        order.sort(Comparator.comparingDouble(i -> -scores[i]));

        boolean[][] taken = new boolean[THRESHOLDS][trueClasses.length];
        var counts = new TreeMap<Integer, Integer>();
        for (int i : order) {
            int c = predictedClasses[i];
            if (counts.merge(c, 1, Integer::sum) > MAX_DETECTIONS) continue;
            double[] overlaps = new double[trueClasses.length];
            for (int j = 0; j < trueClasses.length; j++) {
                if (trueClasses[j] == c) overlaps[j] = overlap.of(i, j);
            }
            boolean[] matched = new boolean[THRESHOLDS];
            for (int t = 0; t < THRESHOLDS; t++) {
                double best = 0.5 + 0.05 * t - 1e-10;
                int match = -1;
                for (int j = 0; j < trueClasses.length; j++) {
                    if (trueClasses[j] == c && !taken[t][j] && overlaps[j] >= best) {
                        best = overlaps[j];
                        match = j;
                    }
                }
                if (match >= 0) {
                    taken[t][match] = true;
                    matched[t] = true;
                }
            }
            predictions.computeIfAbsent(c, k -> new ArrayList<>()).add(new Scored(scores[i], matched));
        }
    }

    DetectionMetrics compute() {
        var perClass = new TreeMap<Integer, Double>();
        double map50 = 0, map75 = 0, map = 0;
        for (var entry : truths.entrySet()) {
            var list = new ArrayList<>(predictions.getOrDefault(entry.getKey(), List.of()));
            list.sort(Comparator.comparingDouble(s -> -s.score()));
            double mean = 0;
            for (int t = 0; t < THRESHOLDS; t++) {
                double ap = averagePrecision(list, t, entry.getValue());
                mean += ap / THRESHOLDS;
                if (t == 0) map50 += ap;
                if (t == 5) map75 += ap;
            }
            perClass.put(entry.getKey(), mean);
            map += mean;
        }
        int classes = Math.max(1, truths.size());

        // The single score threshold with the best F1 at IoU 0.5 over all classes.
        var all = new ArrayList<Scored>();
        for (var list : predictions.values()) all.addAll(list);
        all.sort(Comparator.comparingDouble(s -> -s.score()));
        int total = truths.values().stream().mapToInt(Integer::intValue).sum();
        double precision = 0, recall = 0, f1 = 0;
        int hits = 0;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).matched()[0]) hits++;
            if (i + 1 < all.size() && all.get(i + 1).score() == all.get(i).score()) continue;
            double p = (double) hits / (i + 1), r = total == 0 ? 0 : (double) hits / total;
            double f = p + r == 0 ? 0 : 2 * p * r / (p + r);
            if (f > f1) {
                f1 = f;
                precision = p;
                recall = r;
            }
        }
        return new DetectionMetrics(map50 / classes, map75 / classes, map / classes, precision, recall, f1, perClass);
    }

    private static double averagePrecision(List<Scored> list, int threshold, int truths) {
        double[] precision = new double[list.size()];
        double[] recall = new double[list.size()];
        int hits = 0;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).matched()[threshold]) hits++;
            precision[i] = (double) hits / (i + 1);
            recall[i] = (double) hits / truths;
        }
        for (int i = precision.length - 2; i >= 0; i--) precision[i] = Math.max(precision[i], precision[i + 1]);
        double sum = 0;
        int i = 0;
        for (int point = 0; point <= 100; point++) {
            // Compared as integers: recall >= point / 100.
            while (i < recall.length && recall[i] * 100 < point - 1e-9) i++;
            if (i < recall.length) sum += precision[i];
        }
        return sum / 101;
    }

    void reset() {
        predictions.clear();
        truths.clear();
    }
}
