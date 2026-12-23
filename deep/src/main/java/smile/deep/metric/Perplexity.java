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

import smile.deep.Functional;
import smile.deep.Reduction;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * The perplexity of a language model, the exponential of the mean cross entropy of the tokens.
 * The output is the logits [..., vocabulary] and the target the token ids [...].
 *
 * @author Haifeng Li
 */
public class Perplexity implements Metric {
    private final long ignoreIndex;
    /** The sum of the cross entropy and the number of tokens. */
    private Tensor loss, size;

    /**
     * Constructor, which ignores the target -100.
     */
    public Perplexity() {
        this(-100);
    }

    /**
     * Constructor.
     * @param ignoreIndex the target to ignore, such as padding.
     */
    public Perplexity(long ignoreIndex) {
        this.ignoreIndex = ignoreIndex;
    }

    @Override
    public String name() {
        return "Perplexity";
    }

    @Override
    public void update(Tensor output, Tensor target) {
        var scope = new AutoScope();
        Tensor.push(scope);
        try {
            // Half precision is too coarse for the softmax of a vocabulary.
            Tensor logits = output.detach()
                    .to(output.dtype() == ScalarType.Double ? ScalarType.Double : ScalarType.Float)
                    .reshape(-1, output.size((int) output.dim() - 1));
            Tensor tokens = target.to(ScalarType.Int64).reshape(-1);
            loss = Metrics.add(loss, Functional.crossEntropy(logits, tokens, null, ignoreIndex, 0.0, Reduction.SUM)
                    .to(ScalarType.Double));
            size = Metrics.add(size, tokens.ne((double) ignoreIndex).to(ScalarType.Int64).sum());
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public double compute() {
        if (size == null) return Double.NaN;
        return Math.exp(Metrics.values(loss)[0] / Metrics.values(size)[0]);
    }

    @Override
    public boolean higherIsBetter() {
        return false;
    }

    @Override
    public Metric merge(Metric other) {
        Perplexity o = Metrics.same(this, other);
        if (o.size != null) {
            loss = Metrics.add(loss, o.loss);
            size = Metrics.add(size, o.size);
        }
        return this;
    }

    @Override
    public void reset() {
        if (size != null) {
            loss.close();
            size.close();
        }
        loss = null;
        size = null;
    }

    @Override
    public String toString() {
        return String.format("%s = %.4f", name(), compute());
    }
}
