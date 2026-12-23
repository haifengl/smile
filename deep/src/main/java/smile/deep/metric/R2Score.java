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

import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * The coefficient of determination, 1 - SSE / SST, of a single output. It is NaN if the target
 * is constant.
 *
 * @author Haifeng Li
 */
public class R2Score implements Metric {
    /** The number of samples. */
    private long size;
    /** The mean of the target, its sum of squared deviations, and the squared errors. */
    private Tensor mean, deviations, errors;

    /**
     * Constructor.
     */
    public R2Score() {
    }

    @Override
    public String name() {
        return "R2";
    }

    @Override
    public void update(Tensor output, Tensor target) {
        var scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor y = output.detach().to(ScalarType.Double).reshape(-1);
            Tensor t = target.to(ScalarType.Double).reshape(-1);
            if (y.size(0) != t.size(0)) {
                throw new IllegalArgumentException("Output and target don't match");
            }
            Tensor m = t.mean();
            add(t.size(0), m, t.sub(m).square().sum(), y.sub(t).square().sum());
        } finally {
            Tensor.pop();
        }
    }

    /** Combines the moments of two samples, which stays accurate for a large mean. */
    private void add(long n, Tensor otherMean, Tensor otherDeviations, Tensor otherErrors) {
        if (n == 0) return;
        if (size > 0) {
            try (Tensor delta = otherMean.sub(mean); Tensor squared = delta.square();
                 Tensor between = squared.mul((double) size * n / (size + n)); Tensor shift = delta.mul((double) n / (size + n))) {
                deviations.add_(between);
                mean.add_(shift);
            }
            deviations.add_(otherDeviations);
            errors.add_(otherErrors);
        } else {
            mean = Metrics.add(null, otherMean);
            deviations = Metrics.add(null, otherDeviations);
            errors = Metrics.add(null, otherErrors);
        }
        size += n;
    }

    @Override
    public double compute() {
        if (size == 0) return Double.NaN;
        double total = Metrics.values(deviations)[0];
        return total == 0 ? Double.NaN : 1 - Metrics.values(errors)[0] / total;
    }

    @Override
    public Metric merge(Metric other) {
        R2Score o = Metrics.same(this, other);
        add(o.size, o.mean, o.deviations, o.errors);
        return this;
    }

    @Override
    public void reset() {
        if (size > 0) {
            mean.close();
            deviations.close();
            errors.close();
        }
        size = 0;
    }

    @Override
    public String toString() {
        return String.format("%s = %.4f", name(), compute());
    }
}
