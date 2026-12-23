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
 * Reduces bags of embeddings to one vector each, without materializing the embeddings.
 *
 * @author Haifeng Li
 */
public class EmbeddingBagLayer extends LayerBlock {
    private final Tensor weight;
    private final String mode;

    /**
     * Constructor.
     * @param size the number of embeddings.
     * @param dim the embedding dimension.
     * @param mode "sum", "mean" or "max".
     */
    public EmbeddingBagLayer(int size, int dim, String mode) {
        super("EmbeddingBag");
        this.weight = addParameter("weight", Tensor.randn(size, dim));
        this.mode = mode;
    }

    /**
     * Reduces bags of different lengths.
     * @param indices the indices of all bags, one after the other.
     * @param offsets the position where each bag starts.
     * @return the [bags, dim] result.
     */
    public Tensor forward(Tensor indices, Tensor offsets) {
        return Functional.embeddingBag(weight, indices, offsets, mode);
    }

    /**
     * Reduces bags of one length.
     * @param input the [bags, length] indices.
     * @return the [bags, dim] result.
     */
    @Override
    public Tensor forward(Tensor input) {
        long[] shape = input.shape();
        try (Tensor indices = input.flatten();
             Tensor offsets = Tensor.arange(0, shape[0] * shape[1], shape[1])) {
            return forward(indices, offsets);
        }
    }
}
