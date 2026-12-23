/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.metric;

import smile.deep.tensor.Tensor;

/**
 * Recall or true positive rate (TPR) (also called hit rate, sensitivity) is
 * a statistical measures of the performance of a binary classification test.
 * Recall is the proportion of actual positives which are correctly identified
 * as such.
 * <pre>
 *     TPR = TP / P = TP / (TP + FN)
 * </pre>
 * Recall and precision are closely related to the concepts of type I and
 * type II errors. For any test, there is usually a trade-off between the
 * measures. This trade-off can be represented graphically using an ROC curve.
 * <p>
 * In this implementation, the class label 1 is regarded as positive and 0
 * is regarded as negative.
 *
 * @author Haifeng Li
 */
public class Recall implements Metric {
    /** The aggregating strategy for multi-classes. */
    final Averaging strategy;
    /** The threshold for converting input into binary labels. */
    final double threshold;
    /** True positive. */
    Tensor tp;
    /** Sample size per class. */
    Tensor size;

    /**
     * Constructor.
     */
    public Recall() {
        this(0.5);
    }

    /**
     * Constructor.
     * @param threshold The threshold for converting input into binary labels.
     */
    public Recall(double threshold) {
        this.strategy = null;
        this.threshold = threshold;
    }

    /**
     * Constructor.
     * @param strategy The aggregating strategy for multi-classes.
     */
    public Recall(Averaging strategy) {
        this.strategy = strategy;
        this.threshold = 0.5;
    }

    @Override
    public String toString() {
        return String.format("%s = %.2f", name(), 100 * compute());
    }

    @Override
    public String name() {
        return strategy == null ? "Recall" : strategy + "-Recall";
    }

    @Override
    public void update(Tensor output, Tensor target) {
        long numClasses = output.dim() == 2 ? output.size(1) : 2;
        if (numClasses > 2 && strategy == null) {
            throw new IllegalArgumentException("Averaging strategy is null for multi-class");
        }

        if (this.tp == null) {
            long length = strategy == Averaging.Macro || strategy == Averaging.Weighted ? numClasses : 1;
            this.tp = output.newZeros(length);
            this.size = output.newZeros(numClasses);
            // The states outlive any scope of the caller.
            this.tp.detachFromScopes();
            this.size.detachFromScopes();
        }

        Tensor prediction = output.dim() == 2 ?
                output.argmax(1, false) : // get the index of the max log-probability
                Tensor.where(output.lt(threshold), 0, 1);  // get class label by thresholding

        Tensor tp;
        Tensor one = target.newOnes(target.size(0));
        Tensor size = target.newZeros(numClasses).scatterReduce_(0, target, one, "sum");
        if (strategy == null) {
            tp = prediction.mul(target).sum();
        } else {
            Tensor eq = prediction.eq(target);
            if (strategy == Averaging.Micro) {
                tp = eq.sum();
            } else {
                tp = target.newZeros(numClasses).scatterReduce_(0, target.get(eq), one, "sum");
            }
            eq.close();
        }

        this.tp.add_(tp);
        this.size.add_(size);
        prediction.close();
        tp.close();
        one.close();
        size.close();
    }

    @Override
    public Metric merge(Metric other) {
        Recall o = Metrics.same(this, other);
        if (o.tp != null) {
            tp = Metrics.add(tp, o.tp);
            size = Metrics.add(size, o.size);
        }
        return this;
    }

    /**
     * Returns the recall of each class, before any averaging is applied.
     * Guard against zero denominator: replace 0-count classes with 1
     * so that TP/1 = 0 recall, avoiding NaN.
     * @return the per-class recall.
     */
    Tensor score() {
        try (Tensor ones     = size.newOnes(size.shape());
             Tensor safeSize = Tensor.where(size.gt(0), size, ones)) {
            return tp.div(safeSize);
        }
    }

    @Override
    public double compute() {
        if (tp == null) return 0.0;

        Tensor recall;
        if (strategy == null || strategy == Averaging.Micro) {
            // Both reduce to a single ratio of true positives over the actual
            // positives (binary) or over all the samples (micro). The per-class
            // guard of score() must not be applied here: counting an empty class
            // as one sample would inflate the denominator and micro recall would
            // no longer be equal to accuracy.
            double positives = strategy == null ? size.getLong(1) : size.sum().doubleValue();
            recall = tp.div(Math.max(1.0, positives));
        } else {
            recall = score();
        }

        var value = switch (strategy) {
            case null -> recall.doubleValue();
            case Micro -> recall.doubleValue();
            case Macro -> recall.mean().doubleValue();
            case Weighted -> Averaging.weighted(recall, size);
        };
        recall.close();
        return value;
    }

    @Override
    public void reset() {
        if (tp != null) {
            tp.fill_(0);
            size.fill_(0);
        }
    }
}
