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
import smile.deep.Functional.Interpolation;

/**
 * Resizes the spatial dimensions of the input.
 *
 * @author Haifeng Li
 */
public class UpsampleLayer extends FunctionalLayer {
    /**
     * Resizes to a given size.
     * @param size the spatial size of the output.
     * @param mode the interpolation.
     * @param alignCorners whether the corner values are kept, for the linear and cubic modes.
     */
    public UpsampleLayer(long[] size, Interpolation mode, boolean alignCorners) {
        super("Upsample", x -> Functional.interpolate(x, size, mode, alignCorners));
    }

    /**
     * Resizes by given factors.
     * @param scales the factor of every spatial dimension.
     * @param mode the interpolation.
     * @param alignCorners whether the corner values are kept, for the linear and cubic modes.
     */
    public UpsampleLayer(double[] scales, Interpolation mode, boolean alignCorners) {
        super("Upsample", x -> Functional.interpolate(x, scales, mode, alignCorners));
    }
}
