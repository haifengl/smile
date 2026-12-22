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
package smile.deep.optim.lr;

import smile.deep.optim.ParamGroup;

/** The option that a schedule cycles together with the learning rate: beta1 of Adam and the like, else momentum. */
final class Momentum {
    private Momentum() {
    }

    static String name(ParamGroup group) {
        if (group.options().containsKey("beta1")) return "beta1";
        if (group.options().containsKey("momentum")) return "momentum";
        throw new IllegalArgumentException("The optimizer has no momentum or beta1 to cycle");
    }
}
