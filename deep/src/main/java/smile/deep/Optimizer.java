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
package smile.deep;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import smile.deep.layer.Layer;
import smile.deep.optim.*;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.AutoScope;

/**
 * Optimization algorithms. An optimizer updates the parameters of its {@link ParamGroup parameter groups} from their
 * gradients, keeping per-parameter state that {@link #state} captures for checkpoints.
 *
 * <p>A new algorithm subclasses this class, passes its default options to the constructor and implements
 * {@link #update}. An optimizer is not thread-safe.
 *
 * @author Haifeng Li
 */
public abstract class Optimizer implements AutoCloseable {
    /** The state of one parameter. */
    protected static final class State {
        private long step;
        private final Map<String, Tensor> slots = new LinkedHashMap<>();
        private final Map<String, Double> values = new LinkedHashMap<>();

        private State() {
        }

        /**
         * Returns a state scalar.
         * @param name the name.
         * @param otherwise the value if it has not been set.
         * @return the value.
         */
        public double value(String name, double otherwise) {
            return values.getOrDefault(name, otherwise);
        }

        /**
         * Stores a state scalar.
         * @param name the name, other than "step".
         * @param value the value.
         */
        public void set(String name, double value) {
            values.put(name, value);
        }

        /**
         * Returns a state tensor.
         * @param name the slot name.
         * @return the tensor, or null if it has not been set.
         */
        public Tensor get(String name) {
            return slots.get(name);
        }

        /**
         * Stores a state tensor, which the optimizer then owns.
         * @param name the slot name.
         * @param tensor the tensor.
         * @return the tensor.
         */
        public Tensor put(String name, Tensor tensor) {
            tensor.detachFromScopes();
            Tensor old = slots.put(name, tensor);
            if (old != null && old != tensor) old.close();
            return tensor;
        }

        private void close() {
            slots.values().forEach(Tensor::close);
            slots.clear();
        }
    }

    /** Parameters that can be updated together by one multi-tensor kernel. */
    private record Bucket(long step, String device, String dtype, Set<String> slots, Map<String, Double> values) {
    }

    private final List<ParamGroup> groups;
    private final Map<Tensor, State> states = new IdentityHashMap<>();

    /**
     * Constructor.
     * @param groups the parameter groups. A parameter may appear only once.
     * @param defaults the options of the algorithm, which include "lr", and their default values.
     */
    protected Optimizer(List<ParamGroup> groups, Map<String, Double> defaults) {
        if (groups.isEmpty()) throw new IllegalArgumentException("No parameter group");
        Set<Long> storage = new HashSet<>();
        for (ParamGroup group : groups) {
            group.attach(defaults);
            for (Tensor p : group.params()) {
                long address = Parameters.address(p);
                if (address != 0 && !storage.add(address)) {
                    throw new IllegalArgumentException("A parameter appears more than once");
                }
                p.detachFromScopes();
            }
        }
        this.groups = List.copyOf(groups);
    }

    /**
     * Updates parameters that share a step count, device, dtype and state slots. It runs without autograd, and
     * tensors created here are released afterwards unless stored in a {@link State}.
     *
     * @param group the parameter group, which holds the options.
     * @param params the parameters, to be updated in place.
     * @param grads their gradients, which must not be modified.
     * @param states their state.
     * @param step the number of this update, starting from 1.
     */
    protected abstract void update(ParamGroup group, Tensor[] params, Tensor[] grads, State[] states, long step);

    /**
     * Returns the state of a parameter, creating it on first use. For algorithms that override {@link #step}.
     *
     * @param parameter a parameter of one of the groups.
     * @return its state.
     */
    protected State state(Tensor parameter) {
        return states.computeIfAbsent(parameter, key -> new State());
    }

    /**
     * Returns whether a tensor given to {@link #loadState} can be a state slot of a parameter. By default it must
     * have the shape of the parameter.
     *
     * @param parameter the parameter.
     * @param slot the slot name.
     * @param tensor the tensor.
     * @return true if the tensor fits.
     */
    protected boolean fits(Tensor parameter, String slot, Tensor tensor) {
        return Arrays.equals(parameter.shape(), tensor.shape());
    }

    /** Updates the parameters that have a gradient. */
    public void step() {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try (var guard = Tensor.noGradGuard()) {
            for (ParamGroup group : groups) {
                Map<Bucket, List<Tensor[]>> buckets = new LinkedHashMap<>();
                Map<Tensor, State> pending = new IdentityHashMap<>();
                for (Tensor p : group.params()) {
                    Tensor grad = p.grad().orElse(null);
                    if (grad == null) continue;
                    State state = states.computeIfAbsent(p, key -> new State());
                    pending.put(p, state);
                    Device device = p.device();
                    var bucket = new Bucket(state.step + 1, device.type() + ":" + device.index(), p.dtype().name(),
                            Set.copyOf(state.slots.keySet()), Map.copyOf(state.values));
                    buckets.computeIfAbsent(bucket, key -> new ArrayList<>()).add(new Tensor[]{p, grad});
                }
                buckets.forEach((bucket, list) -> {
                    int n = list.size();
                    Tensor[] params = new Tensor[n];
                    Tensor[] grads = new Tensor[n];
                    State[] states = new State[n];
                    for (int i = 0; i < n; i++) {
                        params[i] = list.get(i)[0];
                        grads[i] = list.get(i)[1];
                        states[i] = pending.get(params[i]);
                    }
                    update(group, params, grads, states, bucket.step());
                    for (State state : states) state.step = bucket.step();
                });
            }
        } finally {
            Tensor.pop();
        }
    }

    /**
     * Evaluates a closure, which computes the loss and its gradients, and then updates the parameters.
     * @param closure the closure returning the loss.
     * @return the loss.
     */
    public double step(Supplier<Tensor> closure) {
        try (Tensor loss = closure.get()) {
            double value = loss.doubleValue();
            step();
            return value;
        }
    }

    /**
     * Clears the gradients of the parameters.
     * @param setToNone if true, drop the gradient tensors; otherwise fill them with zeros.
     */
    public void zeroGrad(boolean setToNone) {
        for (ParamGroup group : groups) {
            group.params().forEach(p -> p.zeroGrad(setToNone));
        }
    }

    /** Drops the gradients, as {@code zeroGrad(true)}. */
    public void reset() {
        zeroGrad(true);
    }

    /**
     * Returns the parameter groups.
     * @return the parameter groups.
     */
    public List<ParamGroup> paramGroups() {
        return groups;
    }

    /**
     * Sets the learning rate of every group.
     * @param rate the learning rate.
     */
    public void setLearningRate(double rate) {
        if (rate <= 0) throw new IllegalArgumentException("Learning rate must be positive: " + rate);
        groups.forEach(group -> group.set("lr", rate));
    }

    /**
     * Returns the learning rate of each group.
     * @return the learning rates.
     */
    public double[] learningRates() {
        return groups.stream().mapToDouble(group -> group.get("lr")).toArray();
    }

    /**
     * Returns a copy of the optimizer state: group options, step counts and state tensors. Parameters are identified
     * by their position, counting through the groups in order.
     * @return the state, which the caller owns.
     */
    public OptimizerState state() {
        Map<String, Tensor> tensors = new LinkedHashMap<>();
        Map<String, String> scalars = new LinkedHashMap<>();
        scalars.put("optimizer", getClass().getSimpleName());
        scalars.put("groups", Integer.toString(groups.size()));
        int index = 0;
        for (int g = 0; g < groups.size(); g++) {
            ParamGroup group = groups.get(g);
            scalars.put("group." + g + ".size", Integer.toString(group.params().size()));
            for (var option : group.options().entrySet()) {
                scalars.put("group." + g + "." + option.getKey(), Double.toString(option.getValue()));
            }
            for (Tensor p : group.params()) {
                State state = states.get(p);
                if (state != null) {
                    scalars.put(index + ".step", Long.toString(state.step));
                    for (var value : state.values.entrySet()) {
                        scalars.put(index + "." + value.getKey(), Double.toString(value.getValue()));
                    }
                    for (var slot : state.slots.entrySet()) {
                        Tensor copy = Aten.one(AtenOps.CLONE, slot.getValue());
                        copy.detachFromScopes();
                        tensors.put(index + "." + slot.getKey(), copy);
                    }
                }
                index++;
            }
        }
        return new OptimizerState(tensors, scalars);
    }

    /**
     * Restores a state returned by {@link #state} of an optimizer of the same class over parameters of the same
     * shapes and grouping. The tensors are copied, to the device and dtype of their parameters.
     * @param state the state.
     * @throws IllegalArgumentException if the state does not fit, in which case the optimizer is unchanged.
     */
    public void loadState(OptimizerState state) {
        Map<String, String> scalars = state.scalars();
        require(getClass().getSimpleName().equals(scalars.get("optimizer")),
                "State of " + scalars.get("optimizer") + " cannot be loaded into " + getClass().getSimpleName());
        require(Integer.toString(groups.size()).equals(scalars.get("groups")), "Different number of groups");
        List<Tensor> params = new ArrayList<>();
        for (int g = 0; g < groups.size(); g++) {
            ParamGroup group = groups.get(g);
            require(Integer.toString(group.params().size()).equals(scalars.get("group." + g + ".size")),
                    "Different number of parameters in group " + g);
            for (String option : group.options().keySet()) {
                require(scalars.containsKey("group." + g + "." + option), "Missing option " + option);
            }
            params.addAll(group.params());
        }
        for (var entry : state.tensors().entrySet()) {
            String key = entry.getKey();
            int index = Integer.parseInt(key.substring(0, key.indexOf('.')));
            require(index >= 0 && index < params.size()
                            && fits(params.get(index), key.substring(key.indexOf('.') + 1), entry.getValue())
                            && scalars.containsKey(index + ".step"),
                    "State tensor does not fit the parameters: " + key);
        }

        states.values().forEach(State::close);
        states.clear();
        for (int g = 0; g < groups.size(); g++) {
            ParamGroup group = groups.get(g);
            for (String option : List.copyOf(group.options().keySet())) {
                group.set(option, Double.parseDouble(scalars.get("group." + g + "." + option)));
            }
        }
        for (int i = 0; i < params.size(); i++) {
            String step = scalars.get(i + ".step");
            if (step == null) continue;
            State s = new State();
            s.step = Long.parseLong(step);
            String prefix = i + ".";
            scalars.forEach((key, value) -> {
                if (key.startsWith(prefix) && !key.equals(prefix + "step")) {
                    s.values.put(key.substring(prefix.length()), Double.parseDouble(value));
                }
            });
            states.put(params.get(i), s);
        }
        state.tensors().forEach((key, tensor) -> {
            int dot = key.indexOf('.');
            Tensor p = params.get(Integer.parseInt(key.substring(0, dot)));
            Tensor copy = Aten.one(AtenOps.CLONE, tensor);
            Tensor placed = copy.to(p.device(), p.dtype());
            if (placed != copy) copy.close();
            states.get(p).put(key.substring(dot + 1), placed);
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    /** Releases the state tensors. */
    @Override
    public void close() {
        states.values().forEach(State::close);
        states.clear();
    }

    /**
     * Builds an optimizer over the parameters of a layer, with optional groups that override options.
     *
     * @param <O> the optimizer class.
     */
    public static final class Builder<O extends Optimizer> {
        private record Group(Predicate<Parameters.NamedParameter> filter, Consumer<ParamGroup> options) {
        }

        private final Layer layer;
        private final Function<List<ParamGroup>, O> factory;
        private final Map<String, Double> options = new LinkedHashMap<>();
        private final List<Group> groups = new ArrayList<>();

        private Builder(Layer layer, double lr, Function<List<ParamGroup>, O> factory) {
            this.layer = layer;
            this.factory = factory;
            options.put("lr", lr);
        }

        /**
         * Sets an option of all groups that do not override it.
         * @param name the option name, e.g. "momentum".
         * @param value the value; booleans are 0 or 1.
         * @return this builder.
         */
        public Builder<O> option(String name, double value) {
            options.put(name, value);
            return this;
        }

        /**
         * Sets the weight decay.
         * @param value the weight decay.
         * @return this builder.
         */
        public Builder<O> weightDecay(double value) {
            return option("weight_decay", value);
        }

        /**
         * Puts the parameters selected by a filter into a group of their own. A parameter joins the first group
         * whose filter selects it.
         * @param filter the parameter filter.
         * @param overrides sets the options of the group.
         * @return this builder.
         */
        public Builder<O> group(Predicate<Parameters.NamedParameter> filter, Consumer<ParamGroup> overrides) {
            groups.add(new Group(filter, overrides));
            return this;
        }

        /**
         * Creates the optimizer.
         * @return the optimizer.
         */
        public O build() {
            List<List<Tensor>> selected = new ArrayList<>();
            for (int i = 0; i <= groups.size(); i++) selected.add(new ArrayList<>());
            for (var parameter : Parameters.named(layer)) {
                int g = 0;
                while (g < groups.size() && !groups.get(g).filter().test(parameter)) g++;
                selected.get(g).add(parameter.tensor());
            }
            List<ParamGroup> result = new ArrayList<>();
            for (int g = 0; g <= groups.size(); g++) {
                if (selected.get(g).isEmpty()) continue;
                ParamGroup group = new ParamGroup(selected.get(g));
                options.forEach(group::set);
                if (g < groups.size()) groups.get(g).options().accept(group);
                result.add(group);
            }
            return factory.apply(result);
        }
    }

    /**
     * Returns a builder of stochastic gradient descent.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<SGD> sgd(Layer layer, double lr) {
        return new Builder<>(layer, lr, SGD::new);
    }

    /**
     * Returns a builder of Adam.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<Adam> adam(Layer layer, double lr) {
        return new Builder<>(layer, lr, Adam::new);
    }

    /**
     * Returns a builder of AdamW, with a weight decay of 0.01 unless set.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<AdamW> adamW(Layer layer, double lr) {
        return new Builder<>(layer, lr, AdamW::new);
    }

    /**
     * Returns a builder of RMSprop.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<RMSprop> rmsprop(Layer layer, double lr) {
        return new Builder<>(layer, lr, RMSprop::new);
    }

    /**
     * Returns a builder of Adagrad.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<Adagrad> adagrad(Layer layer, double lr) {
        return new Builder<>(layer, lr, Adagrad::new);
    }

    /**
     * Returns a builder of Adadelta.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<Adadelta> adadelta(Layer layer, double lr) {
        return new Builder<>(layer, lr, Adadelta::new);
    }

    /**
     * Returns a builder of Adamax.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<Adamax> adamax(Layer layer, double lr) {
        return new Builder<>(layer, lr, Adamax::new);
    }

    /**
     * Returns a builder of NAdam.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<NAdam> nadam(Layer layer, double lr) {
        return new Builder<>(layer, lr, NAdam::new);
    }

    /**
     * Returns a builder of RAdam.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<RAdam> radam(Layer layer, double lr) {
        return new Builder<>(layer, lr, RAdam::new);
    }

    /**
     * Returns a builder of Lion.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<Lion> lion(Layer layer, double lr) {
        return new Builder<>(layer, lr, Lion::new);
    }

    /**
     * Returns a builder of L-BFGS, which takes a single group and is stepped with a closure.
     * @param layer the module to optimize.
     * @param lr the learning rate.
     * @return the builder.
     */
    public static Builder<LBFGS> lbfgs(Layer layer, double lr) {
        return new Builder<>(layer, lr, LBFGS::new);
    }

    /**
     * Returns a stochastic gradient descent optimizer without momentum.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @return the optimizer.
     */
    public static Optimizer SGD(Model model, double rate) {
        return SGD(model, rate, 0.0, 0.0, 0.0, false);
    }

    /**
     * Returns a stochastic gradient descent optimizer.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @param momentum the momentum factor.
     * @param decay the weight decay (L2 penalty).
     * @param dampening dampening for momentum.
     * @param nesterov enables Nesterov momentum.
     * @return the optimizer.
     */
    public static Optimizer SGD(Model model, double rate, double momentum, double decay, double dampening, boolean nesterov) {
        return sgd(model.net(), rate).option("momentum", momentum).weightDecay(decay)
                .option("dampening", dampening).option("nesterov", nesterov ? 1 : 0).build();
    }

    /**
     * Returns an Adam optimizer.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @return the optimizer.
     */
    public static Optimizer Adam(Model model, double rate) {
        return Adam(model, rate, 0.9, 0.999, 1E-08, 0, false);
    }

    /**
     * Returns an Adam optimizer.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @param beta1 the decay of the running average of the gradient.
     * @param beta2 the decay of the running average of its square.
     * @param eps the term added to the denominator.
     * @param decay the weight decay (L2 penalty).
     * @param amsgrad whether to use the AMSGrad variant.
     * @return the optimizer.
     */
    public static Optimizer Adam(Model model, double rate, double beta1, double beta2, double eps, double decay, boolean amsgrad) {
        return adam(model.net(), rate).option("beta1", beta1).option("beta2", beta2).option("eps", eps)
                .weightDecay(decay).option("amsgrad", amsgrad ? 1 : 0).build();
    }

    /**
     * Returns an AdamW optimizer without weight decay.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @return the optimizer.
     */
    public static Optimizer AdamW(Model model, double rate) {
        return AdamW(model, rate, 0.9, 0.999, 1E-08, 0, false);
    }

    /**
     * Returns an AdamW optimizer.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @param beta1 the decay of the running average of the gradient.
     * @param beta2 the decay of the running average of its square.
     * @param eps the term added to the denominator.
     * @param decay the decoupled weight decay.
     * @param amsgrad whether to use the AMSGrad variant.
     * @return the optimizer.
     */
    public static Optimizer AdamW(Model model, double rate, double beta1, double beta2, double eps, double decay, boolean amsgrad) {
        return adamW(model.net(), rate).option("beta1", beta1).option("beta2", beta2).option("eps", eps)
                .weightDecay(decay).option("amsgrad", amsgrad ? 1 : 0).build();
    }

    /**
     * Returns an RMSprop optimizer.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @return the optimizer.
     */
    public static Optimizer RMSprop(Model model, double rate) {
        return RMSprop(model, rate, 0.99, 1E-08, 0, 0, false);
    }

    /**
     * Returns an RMSprop optimizer.
     * @param model the model to be optimized.
     * @param rate the learning rate.
     * @param alpha the smoothing constant.
     * @param eps the term added to the denominator.
     * @param decay the weight decay (L2 penalty).
     * @param momentum the momentum factor.
     * @param centered whether to normalize by an estimate of the variance.
     * @return the optimizer.
     */
    public static Optimizer RMSprop(Model model, double rate, double alpha, double eps, double decay, double momentum, boolean centered) {
        return rmsprop(model.net(), rate).option("alpha", alpha).option("eps", eps).weightDecay(decay)
                .option("momentum", momentum).option("centered", centered ? 1 : 0).build();
    }
}
