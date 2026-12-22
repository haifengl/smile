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
package smile.deep.tensor;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Finite-difference gradient checker for differentiable tensor functions.
 *
 * <p>The function under test maps double-precision inputs to one output tensor of any shape. The output is reduced to a
 * scalar with a fixed, deterministic projection {@code L = sum(out * w)} so that every output element contributes, and
 * the autograd gradient of {@code L} with respect to each input is compared against central differences computed
 * with {@link Tensor#noGradGuard()} (which also exercises the guard).
 *
 * @author Haifeng Li
 */
public final class GradCheck {
    private GradCheck() {
    }

    /** Default step of the central difference. */
    public static final double EPS = 1E-6;
    /** Default absolute tolerance. */
    public static final double ATOL = 1E-6;
    /** Default relative tolerance. */
    public static final double RTOL = 1E-4;

    /**
     * Checks the gradients of a function with the default tolerances.
     *
     * @param fn     the function; the input tensors are float64 and require grad. Constant arguments (indices, masks)
     *               should be captured by the closure.
     * @param shapes the shapes of the inputs.
     * @param data   the input values, one array per input (row-major).
     * @return the largest relative error observed.
     */
    public static double check(Function<Tensor[], Tensor> fn, long[][] shapes, double[][] data) {
        return check(fn, shapes, data, EPS, ATOL, RTOL);
    }

    /**
     * Checks the gradients of a function.
     *
     * @param fn     the function.
     * @param shapes the shapes of the inputs.
     * @param data   the input values.
     * @param eps    the central-difference step.
     * @param atol   the absolute tolerance.
     * @param rtol   the relative tolerance.
     * @return the largest scaled error {@code |analytic - numeric| / (atol + rtol * |numeric|)} seen; at most 1 passes.
     * @throws AssertionError if any gradient element is outside the tolerance.
     */
    public static double check(Function<Tensor[], Tensor> fn, long[][] shapes, double[][] data,
                               double eps, double atol, double rtol) {
        int n = data.length;
        // Analytic gradients.
        double[][] analytic = new double[n][];
        List<Tensor> live = new ArrayList<>();
        try {
            Tensor[] x = new Tensor[n];
            for (int k = 0; k < n; k++) {
                x[k] = Tensor.of(data[k].clone(), shapes[k]).setRequireGrad(true);
                live.add(x[k]);
            }
            Tensor out = fn.apply(x);
            live.add(out);
            if (!out.getRequireGrad()) {
                throw new AssertionError("output does not require grad: the op did not record an autograd graph");
            }
            double[] w = projection((int) out.length());
            Tensor wt = Tensor.of(w, out.shape());
            live.add(wt);
            Tensor prod = out.mul(wt);
            live.add(prod);
            Tensor loss = prod.sum();
            live.add(loss);
            loss.backward();
            for (int k = 0; k < n; k++) {
                var g = x[k].grad();
                analytic[k] = g.isPresent() ? g.get().doubleArray() : new double[data[k].length];
                g.ifPresent(live::add);
            }
        } finally {
            live.forEach(Tensor::close);
        }

        // Numerical gradients and comparison.
        double worst = 0.0;
        for (int k = 0; k < n; k++) {
            for (int i = 0; i < data[k].length; i++) {
                double orig = data[k][i];
                data[k][i] = orig + eps;
                double plus = value(fn, shapes, data);
                data[k][i] = orig - eps;
                double minus = value(fn, shapes, data);
                data[k][i] = orig;
                double numeric = (plus - minus) / (2 * eps);
                double err = Math.abs(analytic[k][i] - numeric);
                double scaled = err / (atol + rtol * Math.abs(numeric));
                worst = Math.max(worst, scaled);
                if (scaled > 1.0 || Double.isNaN(err)) {
                    throw new AssertionError(String.format(
                            "gradient mismatch for input %d element %d: analytic=%.10g numeric=%.10g (scaled error %.3g)",
                            k, i, analytic[k][i], numeric, scaled));
                }
            }
        }
        return worst;
    }

    private static double value(Function<Tensor[], Tensor> fn, long[][] shapes, double[][] data) {
        List<Tensor> live = new ArrayList<>();
        try (var guard = Tensor.noGradGuard()) {
            Tensor[] x = new Tensor[data.length];
            for (int k = 0; k < data.length; k++) {
                x[k] = Tensor.of(data[k].clone(), shapes[k]);
                live.add(x[k]);
            }
            Tensor out = fn.apply(x);
            live.add(out);
            Tensor wt = Tensor.of(projection((int) out.length()), out.shape());
            live.add(wt);
            Tensor prod = out.mul(wt);
            live.add(prod);
            Tensor loss = prod.sum();
            live.add(loss);
            return loss.doubleValue();
        } finally {
            live.forEach(Tensor::close);
        }
    }

    /** Deterministic non-degenerate projection weights in (-1, 1) with no zeros. */
    private static double[] projection(int n) {
        double[] w = new double[n];
        for (int i = 0; i < n; i++) {
            w[i] = Math.sin(1.7 * i + 0.3) * 0.9 + (i % 2 == 0 ? 0.05 : -0.05);
        }
        return w;
    }

    /**
     * Returns deterministic pseudo-random values in {@code [lo, hi)}.
     *
     * @param n    the number of values.
     * @param seed the seed.
     * @param lo   the lower bound.
     * @param hi   the upper bound.
     * @return the values.
     */
    public static double[] values(int n, long seed, double lo, double hi) {
        var rng = new java.util.SplittableRandom(seed);
        double[] v = new double[n];
        for (int i = 0; i < n; i++) {
            v[i] = lo + (hi - lo) * rng.nextDouble();
        }
        return v;
    }
}
