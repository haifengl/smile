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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import smile.deep.Optimizer;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.AutoScope;

/**
 * Limited-memory BFGS, as {@code torch.optim.LBFGS}. It takes a single parameter group and must be stepped with a
 * closure, which clears the gradients, computes the loss and calls {@code backward}; one {@link #step(Supplier)} may
 * evaluate it many times. Options: lr, max_iter, max_eval (0 for 5/4 of max_iter), tolerance_grad, tolerance_change,
 * history_size, strong_wolfe (1 for a strong Wolfe line search).
 *
 * <p>The state, which covers all parameters as one vector, is kept with the first parameter.
 *
 * @author Haifeng Li
 */
public class LBFGS extends Optimizer {
    /**
     * Constructor.
     * @param groups the parameter group, in a list of one.
     */
    public LBFGS(List<ParamGroup> groups) {
        super(single(groups), defaults());
    }

    private static List<ParamGroup> single(List<ParamGroup> groups) {
        if (groups.size() > 1) throw new IllegalArgumentException("LBFGS takes a single parameter group");
        return groups;
    }

    private static Map<String, Double> defaults() {
        Map<String, Double> options = new LinkedHashMap<>();
        options.put("lr", 1.0);
        options.put("max_iter", 20.0);
        options.put("max_eval", 0.0);
        options.put("tolerance_grad", 1E-7);
        options.put("tolerance_change", 1E-9);
        options.put("history_size", 100.0);
        options.put("strong_wolfe", 0.0);
        return options;
    }

    /**
     * Not supported, since the algorithm re-evaluates the loss.
     * @throws UnsupportedOperationException always.
     */
    @Override
    public void step() {
        throw new UnsupportedOperationException("LBFGS needs a closure: use step(Supplier<Tensor>)");
    }

    @Override
    protected void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step) {
        throw new UnsupportedOperationException("LBFGS does not update parameter by parameter");
    }

    @Override
    protected boolean fits(Tensor parameter, String slot, Tensor tensor) {
        long size = paramGroups().getFirst().params().stream().mapToLong(Tensor::length).sum();
        return tensor.dim() == 1 && tensor.length() == size;
    }

    /** A point of the line search: the step length, the loss, the gradient and the directional derivative there. */
    private record Point(double t, double f, Tensor g, double gtd) {
    }

    /** One step, which owns the temporary tensors. */
    private final class Search {
        private final Supplier<Tensor> closure;
        private final AutoScope temporaries = new AutoScope();
        private final List<Tensor> params = paramGroups().getFirst().params();
        /** The loss of the latest evaluation. */
        private double loss;

        Search(Supplier<Tensor> closure) {
            this.closure = closure;
        }

        private Tensor keep(String op, Object... args) {
            return temporaries.add(Aten.one(op, args));
        }

        /** Runs the closure and returns the gradients as one vector. */
        Tensor evaluate() {
            try (Tensor value = closure.get()) {
                loss = value.doubleValue();
            }
            Tensor[] views = new Tensor[params.size()];
            for (int i = 0; i < views.length; i++) {
                Tensor p = params.get(i);
                Tensor grad = p.grad().map(temporaries::add).orElse(null);
                if (grad == null) grad = keep(AtenOps.ZEROS_LIKE, p);
                views[i] = keep(AtenOps.RESHAPE, grad, new long[]{p.length()});
            }
            return temporaries.add(Tensor.cat(0, views));
        }

        /** params += t * direction. */
        void move(double t, Tensor direction) {
            long offset = 0;
            for (Tensor p : params) {
                Tensor part = keep(AtenOps.NARROW, direction, 0, offset, p.length());
                Tensor shaped = keep(AtenOps.RESHAPE, part, p.shape());
                temporaries.add(Aten.one(AtenOps.ADD_, p, shaped, t));
                offset += p.length();
            }
        }

        double dot(Tensor a, Tensor b) {
            return keep(AtenOps.DOT, a, b).doubleValue();
        }

        double maxAbs(Tensor a) {
            return keep(AtenOps.AMAX, keep(AtenOps.ABS, a)).doubleValue();
        }

        /** The loss and gradient at params + t * direction, leaving the parameters unchanged. */
        Point probe(Tensor[] origin, double t, Tensor direction) {
            move(t, direction);
            Tensor g = evaluate();
            for (int i = 0; i < origin.length; i++) {
                temporaries.add(Aten.one(AtenOps.COPY_, params.get(i), origin[i]));
            }
            return new Point(t, loss, g, dot(g, direction));
        }
    }

    @Override
    public double step(Supplier<Tensor> closure) {
        ParamGroup group = paramGroups().getFirst();
        Search search = new Search(closure);
        try (AutoScope temporaries = search.temporaries) {
            return minimize(group, search);
        }
    }

    private double minimize(ParamGroup group, Search search) {
        double lr = group.get("lr");
        int maxIterations = (int) group.get("max_iter");
        int maxEvaluations = (int) group.get("max_eval");
        if (maxEvaluations == 0) maxEvaluations = maxIterations * 5 / 4;
        double toleranceGrad = group.get("tolerance_grad");
        double toleranceChange = group.get("tolerance_change");
        State state = state(search.params.getFirst());

        Tensor gradient = search.evaluate();
        double original = search.loss;
        double loss = original;
        int evaluations = 1;
        state.set("func_evals", state.value("func_evals", 0) + 1);
        if (search.maxAbs(gradient) <= toleranceGrad) return original;

        long total = (long) state.value("n_iter", 0);
        for (int iteration = 1; iteration <= maxIterations; iteration++) {
            state.set("n_iter", ++total);
            Tensor direction;
            if (total == 1) {
                direction = search.keep(AtenOps.NEG, gradient);
                state.set("history_capacity", group.get("history_size"));
                state.set("h_diag", 1);
            } else {
                direction = direction(search, state, gradient);
            }
            state.put("prev_flat_grad", Aten.one(AtenOps.CLONE, gradient));
            double previous = loss;

            double t = total == 1 ? Math.min(1, 1 / search.keep(AtenOps.SUM, search.keep(AtenOps.ABS, gradient)).doubleValue()) * lr : lr;
            double gtd = search.dot(gradient, direction);
            state.put("d", Aten.one(AtenOps.CLONE, direction));
            state.set("t", t);
            state.set("prev_loss", previous);
            if (gtd > -toleranceChange) break;

            int used = 0;
            boolean optimal = false;
            if (group.get("strong_wolfe") != 0) {
                Tensor[] origin = search.params.stream().map(p -> search.keep(AtenOps.CLONE, p)).toArray(Tensor[]::new);
                var result = strongWolfe(search, origin, t, direction, loss, gradient, gtd, toleranceChange,
                        maxEvaluations - evaluations);
                loss = result.point().f();
                gradient = result.point().g();
                t = result.point().t();
                used = result.evaluations();
                state.set("t", t);
                search.move(t, direction);
                optimal = search.maxAbs(gradient) <= toleranceGrad;
            } else {
                search.move(t, direction);
                if (iteration != maxIterations) {
                    gradient = search.evaluate();
                    loss = search.loss;
                    optimal = search.maxAbs(gradient) <= toleranceGrad;
                    used = 1;
                }
            }
            evaluations += used;
            state.set("func_evals", state.value("func_evals", 0) + used);

            if (iteration == maxIterations || evaluations >= maxEvaluations || optimal) break;
            if (search.maxAbs(direction) * Math.abs(t) <= toleranceChange) break;
            if (Math.abs(loss - previous) < toleranceChange) break;
        }
        return original;
    }

    /**
     * The two-loop recursion. The history of parameter changes s and gradient changes y is a ring of state slots.
     */
    private Tensor direction(Search search, State state, Tensor gradient) {
        int capacity = (int) state.value("history_capacity", 0);
        int size = (int) state.value("history_size", 0);
        int head = (int) state.value("history_head", 0);
        double diagonal = state.value("h_diag", 1);

        Tensor y = search.keep(AtenOps.SUB_TENSOR, gradient, state.get("prev_flat_grad"));
        Tensor s = search.keep(AtenOps.MUL_SCALAR, state.get("d"), state.value("t", 0));
        double ys = search.dot(y, s);
        if (ys > 1E-10 && capacity > 0) {
            int slot = (head + size) % capacity;
            if (size == capacity) head = (head + 1) % capacity;
            else size++;
            state.put("y." + slot, Aten.one(AtenOps.CLONE, y));
            state.put("s." + slot, Aten.one(AtenOps.CLONE, s));
            state.set("ro." + slot, 1 / ys);
            diagonal = ys / search.dot(y, y);
            state.set("history_size", size);
            state.set("history_head", head);
            state.set("h_diag", diagonal);
        }

        double[] alpha = new double[size];
        Tensor q = search.keep(AtenOps.NEG, gradient);
        for (int i = size - 1; i >= 0; i--) {
            int slot = (head + i) % capacity;
            alpha[i] = search.dot(state.get("s." + slot), q) * state.value("ro." + slot, 0);
            search.temporaries.add(Aten.one(AtenOps.ADD_, q, state.get("y." + slot), -alpha[i]));
        }
        Tensor r = search.keep(AtenOps.MUL_SCALAR, q, diagonal);
        for (int i = 0; i < size; i++) {
            int slot = (head + i) % capacity;
            double beta = search.dot(state.get("y." + slot), r) * state.value("ro." + slot, 0);
            search.temporaries.add(Aten.one(AtenOps.ADD_, r, state.get("s." + slot), alpha[i] - beta));
        }
        return r;
    }

    private record LineSearch(Point point, int evaluations) {
    }

    /** A port of _strong_wolfe of torch/optim/lbfgs.py. */
    private static LineSearch strongWolfe(Search search, Tensor[] origin, double t, Tensor direction, double f,
                                          Tensor g, double gtd, double toleranceChange, int maxSearch) {
        final double c1 = 1E-4, c2 = 0.9;
        double norm = search.maxAbs(direction);
        Point current = search.probe(origin, t, direction);
        int evaluations = 1;
        Point previous = new Point(0, f, g, gtd);
        Point[] bracket = null;
        boolean done = false;
        int iteration = 0;
        while (iteration < maxSearch) {
            t = current.t();
            if (current.f() > f + c1 * t * gtd || (iteration > 1 && current.f() >= previous.f())) {
                bracket = new Point[]{previous, current};
                break;
            }
            if (Math.abs(current.gtd()) <= -c2 * gtd) {
                bracket = new Point[]{current, current};
                done = true;
                break;
            }
            if (current.gtd() >= 0) {
                bracket = new Point[]{previous, current};
                break;
            }
            double next = interpolate(previous, current, t + 0.01 * (t - previous.t()), t * 10);
            previous = current;
            current = search.probe(origin, next, direction);
            evaluations++;
            iteration++;
        }
        if (iteration == maxSearch) bracket = new Point[]{new Point(0, f, g, gtd), current};

        boolean insufficient = false;
        int low = bracket[0].f() <= bracket[1].f() ? 0 : 1;
        while (!done && iteration < maxSearch) {
            double left = Math.min(bracket[0].t(), bracket[1].t());
            double right = Math.max(bracket[0].t(), bracket[1].t());
            if ((right - left) * norm < toleranceChange) break;
            t = interpolate(bracket[0], bracket[1],
                    Math.min(bracket[0].t(), bracket[1].t()), Math.max(bracket[0].t(), bracket[1].t()));
            double margin = 0.1 * (right - left);
            if (Math.min(right - t, t - left) < margin) {
                if (insufficient || t >= right || t <= left) {
                    t = Math.abs(t - right) < Math.abs(t - left) ? right - margin : left + margin;
                    insufficient = false;
                } else {
                    insufficient = true;
                }
            } else {
                insufficient = false;
            }
            current = search.probe(origin, t, direction);
            evaluations++;
            iteration++;
            int high = 1 - low;
            if (current.f() > f + c1 * t * gtd || current.f() >= bracket[low].f()) {
                bracket[high] = current;
                low = bracket[0].f() <= bracket[1].f() ? 0 : 1;
            } else {
                if (Math.abs(current.gtd()) <= -c2 * gtd) {
                    done = true;
                } else if (current.gtd() * (bracket[high].t() - bracket[low].t()) >= 0) {
                    bracket[high] = bracket[low];
                }
                bracket[low] = current;
            }
        }
        return new LineSearch(bracket[low], evaluations);
    }

    /** The minimizer of the cubic through two points, clamped to [min, max]. */
    private static double interpolate(Point a, Point b, double min, double max) {
        double d1 = a.gtd() + b.gtd() - 3 * (a.f() - b.f()) / (a.t() - b.t());
        double square = d1 * d1 - a.gtd() * b.gtd();
        if (square >= 0) {
            double d2 = Math.sqrt(square);
            double position = a.t() <= b.t()
                    ? b.t() - (b.t() - a.t()) * ((b.gtd() + d2 - d1) / (b.gtd() - a.gtd() + 2 * d2))
                    : a.t() - (a.t() - b.t()) * ((a.gtd() + d2 - d1) / (a.gtd() - b.gtd() + 2 * d2));
            return Math.min(Math.max(position, min), max);
        }
        return (min + max) / 2;
    }
}
