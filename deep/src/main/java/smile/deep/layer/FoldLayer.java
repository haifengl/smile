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

/**
 * Adds columns of sliding blocks back into an image.
 *
 * @author Haifeng Li
 */
public class FoldLayer extends FunctionalLayer {
    /**
     * Constructor.
     * @param outputSize the spatial size of the output.
     * @param kernel the block size.
     * @param dilation the spacing of the block elements.
     * @param padding the zero padding on both sides.
     * @param stride the block step.
     */
    public FoldLayer(long[] outputSize, long[] kernel, long[] dilation, long[] padding, long[] stride) {
        super("Fold", x -> Functional.fold(x, outputSize, kernel, dilation, padding, stride));
    }
}
