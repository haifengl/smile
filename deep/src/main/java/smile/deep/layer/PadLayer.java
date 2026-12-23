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
import smile.deep.Functional.Padding;

/**
 * Pads the trailing dimensions of the input.
 *
 * @author Haifeng Li
 */
public class PadLayer extends FunctionalLayer {
    /**
     * Constructor.
     * @param mode how to fill the padding.
     * @param value the fill value of constant padding.
     * @param padding the (before, after) pairs, starting from the last dimension.
     */
    public PadLayer(Padding mode, double value, long... padding) {
        super("Pad", x -> Functional.pad(x, padding, mode, value));
    }
}
