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
 * Maximum of each 3d window.
 *
 * @author Haifeng Li
 */
public class MaxPool3dLayer extends FunctionalLayer {
    /**
     * Constructor.
     * @param kernel the window size in every dimension.
     * @param stride the window step.
     * @param padding the padding on both sides.
     */
    public MaxPool3dLayer(int kernel, int stride, int padding) {
        super("MaxPool3d", x -> Functional.maxPool3d(x, new long[] {kernel, kernel, kernel}, new long[] {stride, stride, stride},
                new long[] {padding, padding, padding}, new long[] {1, 1, 1}, false));
    }

    /**
     * Constructor.
     * @param kernel the window size in every dimension.
     */
    public MaxPool3dLayer(int kernel) {
        this(kernel, kernel, 0);
    }
}
