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

/**
 * The precision and recall at every threshold of binary scores. {@link #compute()} is the
 * average precision.
 *
 * @author Haifeng Li
 */
public class PrecisionRecallCurve extends AveragePrecision {
    /**
     * The points of the curve, as in scikit-learn: the thresholds increase, and the last point,
     * precision 1 at recall 0, has no threshold.
     *
     * @param precision the precision of the samples scored at least the threshold.
     * @param recall the recall of the samples scored at least the threshold.
     * @param thresholds the distinct scores.
     */
    public record Points(double[] precision, double[] recall, double[] thresholds) {
    }

    /**
     * Constructor.
     */
    public PrecisionRecallCurve() {
    }

    /**
     * Returns the curve.
     * @return the points.
     */
    public Points points() {
        double[][] data = binary();
        Curve curve = curve(data[0], positives(data[1], 1));
        int n = curve.tp().length;
        long total = n == 0 ? 0 : curve.tp()[n - 1];
        double[] precision = new double[n + 1];
        double[] recall = new double[n + 1];
        double[] thresholds = new double[n];
        for (int i = 0; i < n; i++) {
            int j = n - 1 - i;
            precision[i] = (double) curve.tp()[j] / (curve.tp()[j] + curve.fp()[j]);
            recall[i] = total == 0 ? Double.NaN : (double) curve.tp()[j] / total;
            thresholds[i] = curve.thresholds()[j];
        }
        precision[n] = 1;
        recall[n] = 0;
        return new Points(precision, recall, thresholds);
    }
}
