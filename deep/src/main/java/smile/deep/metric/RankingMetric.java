/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.metric;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * A metric of how scores rank positives against negatives. It keeps all scores and targets.
 * For scores [batch, class] with two or more classes, each class is ranked against the others,
 * and the value is the mean over the classes.
 *
 * @author Haifeng Li
 */
abstract class RankingMetric implements Metric {
    private final List<Tensor> scores = new ArrayList<>();
    private final List<Tensor> targets = new ArrayList<>();
    /** The number of score columns, 0 before the first update. */
    private int columns;

    @Override
    public void update(Tensor output, Tensor target) {
        var scope = new AutoScope();
        Tensor.push(scope);
        try {
            int n = output.dim() == 2 && output.size(1) > 1 ? (int) output.size(1) : 1;
            if (columns != 0 && n != columns) {
                throw new IllegalArgumentException("The number of classes changed from " + columns + " to " + n);
            }
            Tensor score = output.detach().to(ScalarType.Double).reshape(-1, n).copy();
            Tensor label = target.to(ScalarType.Int64).reshape(-1).copy();
            if (score.size(0) != label.size(0)) {
                throw new IllegalArgumentException("Output and target don't match");
            }
            columns = n;
            score.detachFromScopes();
            label.detachFromScopes();
            scores.add(score);
            targets.add(label);
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public Metric merge(Metric other) {
        RankingMetric o = Metrics.same(this, other);
        if (columns != 0 && o.columns != 0 && columns != o.columns) {
            throw new IllegalArgumentException("Different numbers of classes");
        }
        for (int i = 0; i < o.scores.size(); i++) {
            Tensor score = o.scores.get(i).copy();
            Tensor label = o.targets.get(i).copy();
            score.detachFromScopes();
            label.detachFromScopes();
            scores.add(score);
            targets.add(label);
        }
        if (o.columns != 0) columns = o.columns;
        return this;
    }

    @Override
    public void reset() {
        scores.forEach(Tensor::close);
        targets.forEach(Tensor::close);
        scores.clear();
        targets.clear();
        columns = 0;
    }

    @Override
    public double compute() {
        return results().get(name());
    }

    @Override
    public Map<String, Double> results() {
        Map<String, Double> results = new LinkedHashMap<>();
        if (columns == 0) {
            results.put(name(), Double.NaN);
            return results;
        }
        double[][] score = scores.stream().map(Metrics::values).toArray(double[][]::new);
        double[][] label = targets.stream().map(Metrics::values).toArray(double[][]::new);
        double[] labels = concat(label, 1, 0);
        if (columns == 1) {
            results.put(name(), value(concat(score, 1, 0), positives(labels, 1)));
            return results;
        }
        double[] values = new double[columns];
        for (int c = 0; c < columns; c++) {
            values[c] = value(concat(score, columns, c), positives(labels, c));
        }
        results.put(name(), Arrays.stream(values).average().orElse(Double.NaN));
        for (int c = 0; c < columns; c++) {
            results.put(name() + "[" + c + "]", values[c]);
        }
        return results;
    }

    /** Returns the value of one ranking, NaN if it is undefined. */
    abstract double value(double[] scores, boolean[] positive);

    /** Returns the cumulative true and false positives, of each distinct score from the largest. */
    static Curve curve(double[] scores, boolean[] positive) {
        Integer[] order = new Integer[scores.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
        Arrays.sort(order, (i, j) -> Double.compare(scores[j], scores[i]));
        long[] tp = new long[scores.length];
        long[] fp = new long[scores.length];
        double[] thresholds = new double[scores.length];
        long t = 0;
        long f = 0;
        int n = 0;
        for (int i = 0; i < order.length; i++) {
            if (positive[order[i]]) t++; else f++;
            if (i + 1 == order.length || scores[order[i + 1]] != scores[order[i]]) {
                tp[n] = t;
                fp[n] = f;
                thresholds[n++] = scores[order[i]];
            }
        }
        return new Curve(Arrays.copyOf(tp, n), Arrays.copyOf(fp, n), Arrays.copyOf(thresholds, n));
    }

    record Curve(long[] tp, long[] fp, double[] thresholds) {
    }

    /** Returns the scores and targets of the first update, to check that a curve applies. */
    final double[][] binary() {
        if (columns > 1) {
            throw new IllegalStateException(name() + " has " + columns + " classes; a curve needs binary scores");
        }
        double[][] score = scores.stream().map(Metrics::values).toArray(double[][]::new);
        double[][] label = targets.stream().map(Metrics::values).toArray(double[][]::new);
        return new double[][] {concat(score, 1, 0), concat(label, 1, 0)};
    }

    static boolean[] positives(double[] labels, int positive) {
        boolean[] result = new boolean[labels.length];
        for (int i = 0; i < labels.length; i++) result[i] = labels[i] == positive;
        return result;
    }

    /** Concatenates one column of row-major matrices. */
    private static double[] concat(double[][] parts, int columns, int column) {
        int rows = 0;
        for (double[] part : parts) rows += part.length / columns;
        double[] result = new double[rows];
        int i = 0;
        for (double[] part : parts) {
            for (int j = column; j < part.length; j += columns) result[i++] = part[j];
        }
        return result;
    }

    @Override
    public String toString() {
        return String.format("%s = %.4f", name(), compute());
    }
}
