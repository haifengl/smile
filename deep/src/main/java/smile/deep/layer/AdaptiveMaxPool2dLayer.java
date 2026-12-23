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
 * Takes the maximum of windows chosen so that the output has a given size.
 *
 * @author Haifeng Li
 */
public class AdaptiveMaxPool2dLayer extends FunctionalLayer {
    /**
     * Constructor.
     * @param size the output size, 2 values.
     */
    public AdaptiveMaxPool2dLayer(long... size) {
        super("AdaptiveMaxPool2d", x -> Functional.adaptiveMaxPool2d(x, size));
    }
}
