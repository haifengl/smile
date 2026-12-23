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
 * The mean of an error over the elements.
 *
 * @author Haifeng Li
 */
abstract class MeanError implements Metric {
    private Tensor sum;
    private long size;

    /** Returns the errors of the elements. */
    abstract Tensor error(Tensor difference);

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
            sum = Metrics.add(sum, error(y.sub(t)).sum());
            size += t.size(0);
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public double compute() {
        return size == 0 ? Double.NaN : Metrics.values(sum)[0] / size;
    }

    @Override
    public boolean higherIsBetter() {
        return false;
    }

    @Override
    public Metric merge(Metric other) {
        MeanError o = Metrics.same(this, other);
        if (o.sum != null) sum = Metrics.add(sum, o.sum);
        size += o.size;
        return this;
    }

    @Override
    public void reset() {
        if (sum != null) sum.close();
        sum = null;
        size = 0;
    }

    @Override
    public String toString() {
        return String.format("%s = %.4f", name(), compute());
    }
}
