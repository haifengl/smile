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
package smile.deep.optim;

import java.util.function.UnaryOperator;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;

/** Gathers one state slot across a bucket of parameters, creating it on first use. */
final class Slots {
    private Slots() {
    }

    interface Access {
        Tensor get(int i);
        Tensor put(int i, Tensor t);
    }

    static Tensor[] of(Access states, Tensor[] like, UnaryOperator<Tensor> init) {
        Tensor[] slot = new Tensor[like.length];
        for (int i = 0; i < like.length; i++) {
            Tensor t = states.get(i);
            slot[i] = t != null ? t : states.put(i, init.apply(like[i]));
        }
        return slot;
    }

    static Tensor zeros(Tensor like) {
        return Aten.one(AtenOps.ZEROS_LIKE, like);
    }

    static Tensor copy(Tensor t) {
        return Aten.one(AtenOps.CLONE, t);
    }
}
