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

import java.util.LinkedHashMap;
import java.util.Map;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.AutoScope;

/**
 * The counts of samples by their true and predicted classes. The output of the model is the
 * scores [batch, class, ...] with the target [batch, ...] of class indices, probabilities of the
 * positive class of the shape of the target, or predicted class indices. Targets and predictions
 * outside [0, classes), such as an ignored label, are skipped.
 *
 * <p>{@link #compute()} is the share of the counts on the diagonal.
 *
 * @author Haifeng Li
 */
public class ConfusionMatrix implements Metric {
    /** The number of classes. */
    final int classes;
    /** The threshold of the positive class of a probability. */
    final double threshold;
    /** The counts by true and predicted class, flattened. */
    private Tensor counts;

    /**
     * Constructor.
     * @param classes the number of classes, at least 2.
     */
    public ConfusionMatrix(int classes) {
        this(classes, 0.5);
    }

    /**
     * Constructor.
     * @param classes the number of classes, at least 2.
     * @param threshold the threshold of the positive class of a probability.
     */
    public ConfusionMatrix(int classes, double threshold) {
        if (classes < 2) {
            throw new IllegalArgumentException("Invalid number of classes: " + classes);
        }
        this.classes = classes;
        this.threshold = threshold;
    }

    @Override
    public String name() {
        return "ConfusionMatrix";
    }

    @Override
    public void update(Tensor output, Tensor target) {
        var scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor predicted = Metrics.classes(output, target, threshold).reshape(-1);
            Tensor actual = target.to(ScalarType.Int64).reshape(-1);
            if (predicted.size(0) != actual.size(0)) {
                throw new IllegalArgumentException("Output and target don't match");
            }
            Tensor valid = predicted.ge(0).mul(predicted.lt(classes)).mul(actual.ge(0)).mul(actual.lt(classes));
            Tensor cell = actual.get(valid).mul((double) classes).to(ScalarType.Int64).add(predicted.get(valid));
            counts = Metrics.add(counts, Aten.one(AtenOps.BINCOUNT, cell, null, (long) classes * classes));
        } finally {
            Tensor.pop();
        }
    }

    /**
     * Returns the counts.
     * @return the number of samples of true class i predicted as class j, at [i][j].
     */
    public long[][] matrix() {
        long[][] matrix = new long[classes][classes];
        if (counts != null) {
            double[] values = Metrics.values(counts);
            for (int i = 0; i < values.length; i++) {
                matrix[i / classes][i % classes] = (long) values[i];
            }
        }
        return matrix;
    }

    @Override
    public double compute() {
        long[][] matrix = matrix();
        long correct = 0;
        long total = 0;
        for (int i = 0; i < classes; i++) {
            correct += matrix[i][i];
            for (long count : matrix[i]) total += count;
        }
        return total == 0 ? Double.NaN : (double) correct / total;
    }

    @Override
    public Metric merge(Metric other) {
        ConfusionMatrix o = Metrics.same(this, other);
        if (o.classes != classes) {
            throw new IllegalArgumentException("Different numbers of classes");
        }
        if (o.counts != null) counts = Metrics.add(counts, o.counts);
        return this;
    }

    @Override
    public void reset() {
        if (counts != null) counts.close();
        counts = null;
    }

    @Override
    public String toString() {
        return name() + " = " + java.util.Arrays.deepToString(matrix());
    }

    /**
     * Returns the mean of a score over the classes that occur in the target or the predictions,
     * followed by the score of every class, which is NaN for one that doesn't occur.
     */
    Map<String, Double> perClass(Score score) {
        long[][] matrix = matrix();
        double[] scores = new double[classes];
        double sum = 0;
        int present = 0;
        for (int i = 0; i < classes; i++) {
            long actual = 0;
            long predicted = 0;
            for (int j = 0; j < classes; j++) {
                actual += matrix[i][j];
                predicted += matrix[j][i];
            }
            if (actual + predicted == 0) {
                scores[i] = Double.NaN;
            } else {
                scores[i] = score.of(matrix[i][i], actual, predicted);
                sum += scores[i];
                present++;
            }
        }
        Map<String, Double> results = new LinkedHashMap<>();
        results.put(name(), present == 0 ? Double.NaN : sum / present);
        for (int i = 0; i < classes; i++) {
            results.put(name() + "[" + i + "]", scores[i]);
        }
        return results;
    }

    /** A score of one class. */
    interface Score {
        double of(long truePositive, long actual, long predicted);
    }
}
