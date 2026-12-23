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
package smile.deep.layer;

import smile.deep.tensor.Tensor;

/**
 * A full backward hook of a layer. For CUDA it runs on a thread of the autograd engine.
 *
 * @author Haifeng Li
 */
@FunctionalInterface
public interface BackwardHook {
    /**
     * Called during backward. The gradients are released when the method returns: call
     * {@link Tensor#detachFromScopes} on the ones to keep.
     *
     * @param layer the layer.
     * @param gradInput the gradient of the input, or null if the input doesn't require one.
     * @param gradOutput the gradient of the output.
     * @return a replacement of the gradient of the input, or null to keep it.
     */
    Tensor apply(Layer layer, Tensor gradInput, Tensor gradOutput);
}
