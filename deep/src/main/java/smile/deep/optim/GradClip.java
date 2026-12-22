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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.AutoScope;

/**
 * Gradient clipping, as {@code torch.nn.utils.clip_grad_norm_} and {@code clip_grad_value_}. Call it between
 * {@code backward} and the optimizer step. The gradients are changed in place with multi-tensor kernels.
 *
 * @author Haifeng Li
 */
public final class GradClip {
    private GradClip() {
    }

    /**
     * Scales the gradients so that their norm, taken over all of them as one vector, is at most {@code maxNorm}.
     * It does not wait for the device unless {@code errorIfNonFinite} is set.
     *
     * @param params the parameters; those without a gradient are skipped.
     * @param maxNorm the largest norm.
     * @param normType the p of the p-norm, {@code Double.POSITIVE_INFINITY} for the largest absolute value.
     * @param errorIfNonFinite whether to fail, leaving the gradients unchanged, if the norm is NaN or infinite.
     * @return the norm before clipping, a scalar on the device of the first gradient, which the caller owns.
     * @throws IllegalStateException if the norm is not finite and {@code errorIfNonFinite} is set.
     */
    public static Tensor clipNorm(Iterable<Tensor> params, double maxNorm, double normType, boolean errorIfNonFinite) {
        try (AutoScope scope = new AutoScope()) {
            List<Tensor[]> groups = gradients(params, scope);
            if (groups.isEmpty()) return Tensor.zeros(1).reshape(new long[0]);

            var device = groups.getFirst()[0].device();
            List<Tensor> norms = new ArrayList<>();
            for (Tensor[] grads : groups) {
                for (Tensor norm : Aten.call(AtenOps.FOREACH_NORM, grads, normType)) {
                    scope.add(norm);
                    norms.add(scope.add(norm.to(device)));
                }
            }
            Tensor stacked = scope.add(Aten.one(AtenOps.STACK, (Object) norms.toArray(Tensor[]::new)));
            Tensor total = scope.add(Aten.one(AtenOps.LINALG_VECTOR_NORM, stacked, normType));
            if (errorIfNonFinite && !Double.isFinite(total.doubleValue())) {
                throw new IllegalStateException("The norm of the gradients is " + total.doubleValue());
            }

            Tensor denominator = scope.add(total.add(1E-6));
            Tensor ratio = scope.add(Aten.one(AtenOps.MUL_SCALAR,
                    scope.add(Aten.one(AtenOps.RECIPROCAL, denominator)), maxNorm));
            Tensor factor = scope.add(Aten.one(AtenOps.CLAMP_MAX, ratio, 1.0));
            for (Tensor[] grads : groups) {
                Aten.call(AtenOps.FOREACH_MUL_TENSOR_, grads, scope.add(factor.to(grads[0].device())));
            }
            total.detachFromScopes();
            scope.remove(total);
            return total;
        }
    }

    /**
     * Clamps every element of the gradients to [-clipValue, clipValue].
     * @param params the parameters; those without a gradient are skipped.
     * @param clipValue the largest absolute value.
     */
    public static void clipValue(Iterable<Tensor> params, double clipValue) {
        if (!(clipValue >= 0)) throw new IllegalArgumentException("clipValue must not be negative: " + clipValue);
        try (AutoScope scope = new AutoScope()) {
            for (Tensor[] grads : gradients(params, scope)) {
                Aten.call(AtenOps.FOREACH_CLAMP_MIN_, grads, -clipValue);
                Aten.call(AtenOps.FOREACH_CLAMP_MAX_, grads, clipValue);
            }
        }
    }

    /** The gradients, grouped as the multi-tensor kernels require: by device and dtype. */
    private static List<Tensor[]> gradients(Iterable<Tensor> params, AutoScope scope) {
        Map<String, List<Tensor>> groups = new LinkedHashMap<>();
        for (Tensor p : params) {
            Tensor grad = p.grad().map(scope::add).orElse(null);
            if (grad == null) continue;
            var device = grad.device();
            groups.computeIfAbsent(device.type() + ":" + device.index() + ":" + grad.dtype(), key -> new ArrayList<>())
                    .add(grad);
        }
        return groups.values().stream().map(list -> list.toArray(Tensor[]::new)).toList();
    }
}
