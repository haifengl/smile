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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import smile.deep.layer.Layer;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.AutoScope;

/**
 * An exponential moving average of the parameters and buffers of a model, often more accurate than the last weights.
 * The decay warms up as {@code decay * (1 - exp(-t / tau))} at the t-th update, so that the average is not held back
 * by the initial weights. Buffers that are not floating point, such as batch counters, are copied.
 *
 * <p>Call {@link #update} after each optimizer step, and {@link #apply} and {@link #restore} around an evaluation.
 *
 * @author Haifeng Li
 */
public final class ModelEma implements AutoCloseable {
    private final double decay;
    private final double tau;
    private final Map<String, Tensor> average = new LinkedHashMap<>();
    /** The weights of the model while the average is applied to it, else null. */
    private Map<String, Tensor> backup;
    private long updates = 0;

    /**
     * Constructor. The average starts from the current weights.
     * @param model the model.
     * @param decay the final decay, in [0, 1].
     * @param tau the number of updates over which the decay warms up; 0 for no warm-up.
     */
    public ModelEma(Layer model, double decay, double tau) {
        if (!(decay >= 0 && decay <= 1)) throw new IllegalArgumentException("decay must be in [0, 1]: " + decay);
        if (!(tau >= 0)) throw new IllegalArgumentException("tau must not be negative: " + tau);
        this.decay = decay;
        this.tau = tau;
        try (AutoScope scope = new AutoScope()) {
            tensors(model, scope).forEach((name, t) -> average.put(name, copy(t)));
        }
    }

    /** The parameters and buffers, listing tied ones once. */
    private static Map<String, Tensor> tensors(Layer model, AutoScope scope) {
        Map<String, Tensor> all = new LinkedHashMap<>(model.namedParameters());
        all.putAll(model.namedBuffers());
        Set<Long> storage = new HashSet<>();
        Map<String, Tensor> distinct = new LinkedHashMap<>();
        all.forEach((name, t) -> {
            scope.add(t);
            long address = Parameters.address(t);
            if (address == 0 || storage.add(address)) distinct.put(name, t);
        });
        return distinct;
    }

    private static boolean isFloatingPoint(ScalarType type) {
        return switch (type) {
            case Float, Double, Half, BFloat16 -> true;
            default -> false;
        };
    }

    private static Tensor copy(Tensor t) {
        Tensor copy = Aten.one(AtenOps.CLONE, t);
        copy.detachFromScopes();
        return copy;
    }

    private Map<String, Tensor> matching(Layer model, AutoScope scope) {
        Map<String, Tensor> tensors = tensors(model, scope);
        if (!tensors.keySet().equals(average.keySet())) {
            throw new IllegalArgumentException("The model does not have the weights of the average");
        }
        return tensors;
    }

    /**
     * Moves the average toward the weights of the model.
     * @param model the model, or one with the same weights.
     */
    public void update(Layer model) {
        if (backup != null) throw new IllegalStateException("The average is applied to the model: restore it first");
        try (AutoScope scope = new AutoScope()) {
            Map<String, Tensor> current = matching(model, scope);
            updates++;
            double d = tau > 0 ? decay * (1 - Math.exp(-updates / tau)) : decay;
            Map<String, List<Tensor[]>> groups = new LinkedHashMap<>();
            current.forEach((name, t) -> {
                Tensor mean = average.get(name);
                if (isFloatingPoint(mean.dtype())) {
                    var device = mean.device();
                    groups.computeIfAbsent(device.type() + ":" + device.index() + ":" + mean.dtype(),
                            key -> new ArrayList<>()).add(new Tensor[]{mean, t});
                } else {
                    Aten.call(AtenOps.COPY_, mean, t);
                }
            });
            for (List<Tensor[]> group : groups.values()) {
                Tensor[] means = group.stream().map(pair -> pair[0]).toArray(Tensor[]::new);
                Tensor[] values = group.stream().map(pair -> pair[1]).toArray(Tensor[]::new);
                Aten.call(AtenOps.FOREACH_LERP_, means, values, 1 - d);
            }
        }
    }

    /**
     * Puts the average into the model, keeping its weights for {@link #restore}.
     * @param model the model.
     */
    public void apply(Layer model) {
        if (backup != null) throw new IllegalStateException("The average is already applied");
        try (AutoScope scope = new AutoScope()) {
            Map<String, Tensor> current = matching(model, scope);
            backup = new LinkedHashMap<>();
            current.forEach((name, t) -> {
                backup.put(name, copy(t));
                Aten.call(AtenOps.COPY_, t, average.get(name));
            });
        }
    }

    /**
     * Puts back the weights that {@link #apply} replaced.
     * @param model the model given to {@code apply}.
     */
    public void restore(Layer model) {
        if (backup == null) throw new IllegalStateException("The average is not applied");
        try (AutoScope scope = new AutoScope()) {
            matching(model, scope).forEach((name, t) -> Aten.call(AtenOps.COPY_, t, backup.get(name)));
        }
        backup.values().forEach(Tensor::close);
        backup = null;
    }

    /**
     * Returns the number of updates, which sets the decay.
     * @return the number of updates.
     */
    public long updates() {
        return updates;
    }

    /**
     * Returns a copy of the average, by the names of the weights.
     * @return the average, which the caller owns.
     */
    public Map<String, Tensor> state() {
        Map<String, Tensor> state = new LinkedHashMap<>();
        average.forEach((name, t) -> state.put(name, copy(t)));
        return state;
    }

    /**
     * Restores an average returned by {@link #state}.
     * @param state the average, which is copied.
     * @param updates the value of {@link #updates} at that time.
     * @throws IllegalArgumentException if the names or shapes differ, in which case nothing changes.
     */
    public void loadState(Map<String, Tensor> state, long updates) {
        if (!state.keySet().equals(average.keySet()) || !state.entrySet().stream().allMatch(
                e -> java.util.Arrays.equals(e.getValue().shape(), average.get(e.getKey()).shape()))) {
            throw new IllegalArgumentException("The state does not fit the average");
        }
        state.forEach((name, t) -> Aten.call(AtenOps.COPY_, average.get(name), t));
        this.updates = updates;
    }

    /** Releases the average. */
    @Override
    public void close() {
        average.values().forEach(Tensor::close);
        average.clear();
        if (backup != null) backup.values().forEach(Tensor::close);
        backup = null;
    }
}
