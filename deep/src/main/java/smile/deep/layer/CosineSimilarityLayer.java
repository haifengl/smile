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
package smile.deep.layer;

import smile.deep.Functional;
import smile.deep.tensor.Tensor;

/**
 * Cosine similarity along a dimension. It takes two inputs.
 *
 * @author Haifeng Li
 */
public class CosineSimilarityLayer extends LayerBlock {
    private final int dim;
    private final double eps;

    /**
     * Constructor.
     * @param dim the dimension of the vectors.
     * @param eps the lower bound of the norm product.
     */
    public CosineSimilarityLayer(int dim, double eps) {
        super("CosineSimilarity");
        this.dim = dim;
        this.eps = eps;
    }

    /**
     * Forward pass.
     * @param x1 the first input.
     * @param x2 the second input.
     * @return the result.
     */
    public Tensor forward(Tensor x1, Tensor x2) {
        return Functional.cosineSimilarity(x1, x2, dim, eps);
    }

    @Override
    public Tensor forward(Tensor input) {
        throw new UnsupportedOperationException("CosineSimilarityLayer takes two inputs");
    }
}
