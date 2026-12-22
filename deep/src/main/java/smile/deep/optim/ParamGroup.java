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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.tensor.Tensor;

/**
 * Parameters that are optimized with the same options, such as "lr" and "weight_decay".
 *
 * @author Haifeng Li
 */
public final class ParamGroup {
    private final List<Tensor> params;
    private final Map<String, Double> options = new LinkedHashMap<>();
    private boolean attached;
    private Double initialLearningRate;

    /**
     * Constructor.
     * @param params the parameters themselves, not copies, e.g. from {@code Layer.namedParameters()}.
     */
    public ParamGroup(List<Tensor> params) {
        this.params = List.copyOf(params);
    }

    /**
     * Returns the parameters.
     * @return the parameters.
     */
    public List<Tensor> params() {
        return params;
    }

    /**
     * Returns the options. Before the group is given to an optimizer, only those set explicitly.
     * @return the options.
     */
    public Map<String, Double> options() {
        return Collections.unmodifiableMap(options);
    }

    /**
     * Returns an option.
     * @param name the option name.
     * @return the value.
     * @throws IllegalArgumentException if the group has no such option.
     */
    public double get(String name) {
        Double value = options.get(name);
        if (value == null) throw new IllegalArgumentException("Unknown option: " + name);
        return value;
    }

    /**
     * Sets an option. Booleans are 0 or 1.
     * @param name the option name.
     * @param value the value, which must not be negative.
     * @return this group.
     * @throws IllegalArgumentException if the value is invalid, or the optimizer of the group has no such option.
     */
    public ParamGroup set(String name, double value) {
        if (!(value >= 0)) throw new IllegalArgumentException(name + " must not be negative: " + value);
        if ((name.equals("beta1") || name.equals("beta2")) && value >= 1) {
            throw new IllegalArgumentException(name + " must be less than 1: " + value);
        }
        if (attached && !options.containsKey(name)) throw new IllegalArgumentException("Unknown option: " + name);
        options.put(name, value);
        return this;
    }

    /**
     * Returns the learning rate that schedules start from: the "lr" of the group when first asked for, unless set.
     * @return the initial learning rate.
     */
    public double initialLearningRate() {
        if (initialLearningRate == null) initialLearningRate = get("lr");
        return initialLearningRate;
    }

    /**
     * Sets the learning rate that schedules start from.
     * @param rate the initial learning rate.
     */
    public void setInitialLearningRate(double rate) {
        initialLearningRate = rate;
    }

    /**
     * Completes the options with the defaults of an optimizer. Called by the optimizer that takes the group.
     * @param defaults the options of the optimizer and their default values.
     */
    public void attach(Map<String, Double> defaults) {
        if (attached) throw new IllegalArgumentException("The group already belongs to an optimizer");
        for (String name : options.keySet()) {
            if (!defaults.containsKey(name)) throw new IllegalArgumentException("Unknown option: " + name);
        }
        defaults.forEach(options::putIfAbsent);
        attached = true;
    }
}
