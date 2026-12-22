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

import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;

/**
 * The multi-tensor kernels used by the optimizers. Methods ending in "_" change their first argument.
 * Out-of-place results belong to the current {@code AutoScope}.
 */
final class Foreach {
    private Foreach() {
    }

    private static void run(String op, Object... args) {
        Aten.call(op, args);
    }

    static Tensor[] add(Tensor[] x, Tensor[] y, double alpha) {
        return Aten.call(AtenOps.FOREACH_ADD, x, y, alpha);
    }

    static void add_(Tensor[] x, Tensor[] y, double alpha) {
        run(AtenOps.FOREACH_ADD_, x, y, alpha);
    }

    static void addScalar_(Tensor[] x, double value) {
        run(AtenOps.FOREACH_ADD_SCALAR_, x, value);
    }

    static void mul_(Tensor[] x, double value) {
        run(AtenOps.FOREACH_MUL_, x, value);
    }

    static void div_(Tensor[] x, double value) {
        run(AtenOps.FOREACH_DIV_, x, value);
    }

    static void lerp_(Tensor[] x, Tensor[] end, double weight) {
        run(AtenOps.FOREACH_LERP_, x, end, weight);
    }

    static void addcmul_(Tensor[] x, Tensor[] a, Tensor[] b, double value) {
        run(AtenOps.FOREACH_ADDCMUL_, x, a, b, value);
    }

    static Tensor[] addcmul(Tensor[] x, Tensor[] a, Tensor[] b, double value) {
        return Aten.call(AtenOps.FOREACH_ADDCMUL, x, a, b, value);
    }

    static void addcdiv_(Tensor[] x, Tensor[] a, Tensor[] b, double value) {
        run(AtenOps.FOREACH_ADDCDIV_, x, a, b, value);
    }

    static Tensor[] sqrt(Tensor[] x) {
        return Aten.call(AtenOps.FOREACH_SQRT, (Object) x);
    }

    static Tensor[] addScalar(Tensor[] x, double value) {
        return Aten.call(AtenOps.FOREACH_ADD_SCALAR, x, value);
    }

    static Tensor[] mul(Tensor[] x, double value) {
        return Aten.call(AtenOps.FOREACH_MUL, x, value);
    }

    static void mul_(Tensor[] x, Tensor[] y) {
        run(AtenOps.FOREACH_MUL_LIST_, x, y);
    }

    static void div_(Tensor[] x, Tensor[] y) {
        run(AtenOps.FOREACH_DIV_LIST_, x, y);
    }

    static Tensor[] abs(Tensor[] x) {
        return Aten.call(AtenOps.FOREACH_ABS, (Object) x);
    }

    static Tensor[] sign(Tensor[] x) {
        return Aten.call(AtenOps.FOREACH_SIGN, (Object) x);
    }

    static void maximum_(Tensor[] x, Tensor[] y) {
        run(AtenOps.FOREACH_MAXIMUM_, x, y);
    }
}
