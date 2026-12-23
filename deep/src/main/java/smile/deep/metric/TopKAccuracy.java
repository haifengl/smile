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
 * The share of samples whose class is among the k largest scores of an output [batch, class].
 *
 * @author Haifeng Li
 */
public class TopKAccuracy implements Metric {
    private final int k;
    private Tensor correct;
    private long size;

    /**
     * Constructor.
     * @param k the number of largest scores.
     */
    public TopKAccuracy(int k) {
        if (k < 1) {
            throw new IllegalArgumentException("Invalid k: " + k);
        }
        this.k = k;
    }

    @Override
    public String name() {
        return "Top" + k + "Accuracy";
    }

    @Override
    public void update(Tensor output, Tensor target) {
        var scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor index = target.to(ScalarType.Int64).reshape(-1, 1);
            // The class is in the top k if fewer than k scores are larger than its score.
            Tensor larger = output.gt(output.gather(1, index)).to(ScalarType.Int64).sum(1, false);
            correct = Metrics.add(correct, larger.lt(k).to(ScalarType.Int64).sum());
            size += index.size(0);
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public double compute() {
        return size == 0 ? Double.NaN : Metrics.values(correct)[0] / size;
    }

    @Override
    public Metric merge(Metric other) {
        TopKAccuracy o = Metrics.same(this, other);
        if (o.correct != null) correct = Metrics.add(correct, o.correct);
        size += o.size;
        return this;
    }

    @Override
    public void reset() {
        if (correct != null) correct.close();
        correct = null;
        size = 0;
    }

    @Override
    public String toString() {
        return String.format("%s = %.2f", name(), 100 * compute());
    }
}
