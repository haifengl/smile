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
 * The average precision, the sum of the precisions at each threshold weighted by the increase
 * of recall. The inputs are those of {@link AUROC}. It is NaN without positives.
 *
 * @author Haifeng Li
 */
public class AveragePrecision extends RankingMetric {
    /**
     * Constructor.
     */
    public AveragePrecision() {
    }

    @Override
    public String name() {
        return "AveragePrecision";
    }

    @Override
    double value(double[] scores, boolean[] positive) {
        Curve curve = curve(scores, positive);
        int n = curve.tp().length;
        if (n == 0 || curve.tp()[n - 1] == 0) return Double.NaN;
        double sum = 0;
        long tp = 0;
        for (int i = 0; i < n; i++) {
            sum += (double) (curve.tp()[i] - tp) * curve.tp()[i] / (curve.tp()[i] + curve.fp()[i]);
            tp = curve.tp()[i];
        }
        return sum / tp;
    }
}
