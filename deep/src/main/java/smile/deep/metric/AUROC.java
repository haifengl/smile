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
 * The area under the receiver operating characteristic curve. The output is the scores of the
 * positive class (label 1), or the scores [batch, class] of two or more classes, for the mean of
 * each class against the others. It is NaN if the target has only one class.
 *
 * @author Haifeng Li
 */
public class AUROC extends RankingMetric {
    /**
     * Constructor.
     */
    public AUROC() {
    }

    @Override
    public String name() {
        return "AUROC";
    }

    @Override
    double value(double[] scores, boolean[] positive) {
        Curve curve = curve(scores, positive);
        int n = curve.tp().length;
        if (n == 0 || curve.tp()[n - 1] == 0 || curve.fp()[n - 1] == 0) return Double.NaN;
        double area = 0;
        long tp = 0;
        long fp = 0;
        for (int i = 0; i < n; i++) {
            area += (double) (curve.fp()[i] - fp) * (curve.tp()[i] + tp) / 2;
            tp = curve.tp()[i];
            fp = curve.fp()[i];
        }
        return area / ((double) tp * fp);
    }
}
