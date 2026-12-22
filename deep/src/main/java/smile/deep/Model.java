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
package smile.deep;

import java.lang.foreign.MemorySegment;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.optim.lr.ReduceLROnPlateau;
import smile.deep.optim.lr.StepUnit;
import smile.deep.layer.LayerBlock;
import smile.deep.metric.Metric;
import smile.util.AutoScope;
import smile.deep.train.Callback;
import smile.deep.train.ProgressLogger;
import smile.deep.train.TrainContext;
import smile.deep.train.TrainStep;
import smile.deep.train.Trainer;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * The deep learning models.
 *
 * @author Haifeng Li
 */
public class Model implements Function<Tensor, Tensor> {
    /** The neural network. */
    private final LayerBlock net;
    /** The data preprocessing function. */
    private final Function<Tensor, Tensor> transform;
    /** The compute device on which the model is stored. */
    private Device device;
    /** The data type. */
    private ScalarType dtype;
    /** The learning rate scheduler. */
    private LRScheduler scheduler;

    /**
     * Constructor.
     * @param net the neural network.
     */
    public Model(LayerBlock net) {
        this(net, null);
    }

    /**
     * Constructor.
     * @param net the neural network.
     * @param transform the optional data preprocessing function.
     */
    public Model(LayerBlock net, Function<Tensor, Tensor> transform) {
        this.net = net;
        this.transform = transform;
    }

    @Override
    public String toString() {
        return net.toString();
    }

    /**
     * Returns the neural network, e.g. to build an optimizer of its parameters.
     * @return the network.
     */
    public LayerBlock net() {
        return net;
    }

    /**
     * Returns the native {@code ST_Module} handle of the network.
     * @return the native {@code ST_Module} handle.
     */
    public MemorySegment module() {
        return net.module();
    }

    /**
     * Returns true if the layer block is in training mode.
     * @return true if the layer block is in training mode.
     */
    public boolean isTraining() {
        return net.isTraining();
    }

    /**
     * Sets the model in the training mode.
     * @return this model.
     */
    public Model train() {
        net.train();
        return this;
    }

    /**
     * Sets the model in the evaluation/inference mode.
     * @return this model.
     */
    public Model eval() {
        net.eval();
        return this;
    }

    /**
     * Returns the device on which the model is stored.
     * @return the compute device.
     */
    public Device device() {
        return device;
    }

    /**
     * Returns the data type.
     * @return the data type.
     */
    public ScalarType dtype() {
        return dtype;
    }

    /**
     * Moves the model to a device.
     * @param device the compute device.
     * @return this model.
     */
    public Model to(Device device) {
        this.device = device;
        net.to(device);
        return this;
    }

    /**
     * Moves the model to a device.
     * @param device the compute device.
     * @param dtype the data type.
     * @return this model.
     */
    public Model to(Device device, ScalarType dtype) {
        this.device = device;
        this.dtype = dtype;
        net.to(device, dtype);
        return this;
    }

    /**
     * Loads a checkpoint.
     * @param path the checkpoint file path.
     * @return this model.
     */
    public Model load(String path) {
        net.load(path);
        return this;
    }

    /**
     * Serialize the model as a checkpoint.
     * @param path the checkpoint file path.
     * @return this model.
     */
    public Model save(String path) {
        net.save(path);
        return this;
    }

    @Override
    public Tensor apply(Tensor input) {
        return forward(input);
    }

    /**
     * Forward propagation (or forward pass) through the model.
     *
     * @param input the input tensor.
     * @return the output tensor.
     */
    public Tensor forward(Tensor input) {
        if (device != null && !device.equals(input.device())) {
            try (Tensor moved = input.to(device)) {
                return net.apply(moved);
            }
        }
        return net.apply(input);
    }

    /**
     * Sets the learning rate scheduler, which {@link #train} steps after each batch or each epoch according to its
     * {@link LRScheduler#unit unit}. It must schedule the optimizer given to {@code train}.
     *
     * @param scheduler the scheduler, or null for none.
     * @throws IllegalArgumentException for {@link ReduceLROnPlateau}, which needs a metric that this loop does not
     * provide.
     */
    public void setScheduler(LRScheduler scheduler) {
        if (scheduler instanceof ReduceLROnPlateau) {
            throw new IllegalArgumentException("train() does not support ReduceLROnPlateau");
        }
        this.scheduler = scheduler;
    }

    /**
     * Trains the model.
     * @param epochs the number of training epochs.
     * @param optimizer the optimization algorithm.
     * @param loss the loss function.
     * @param train the training data.
     */
    public void train(int epochs, Optimizer optimizer, Loss loss, Dataset train) {
        train(epochs, optimizer, loss, train, null, null);
    }

    /**
     * Trains the model. This is a shorthand for {@link Trainer}, which offers
     * more options. It logs the loss every 100 steps and, with validation data,
     * the metrics after each epoch.
     * @param epochs the number of training epochs.
     * @param optimizer the optimization algorithm.
     * @param loss the loss function.
     * @param train the training data.
     * @param test optional validation data.
     * @param checkpoint optional checkpoint file path.
     * @param metrics the evaluation metrics.
     */
    public void train(int epochs, Optimizer optimizer, Loss loss, Dataset train, Dataset test, String checkpoint, Metric... metrics) {
        if (epochs <= 0) throw new IllegalArgumentException("epochs must be positive: " + epochs);
        if (test != null && metrics.length == 0) {
            throw new IllegalArgumentException("Validation dataset is provided without metrics");
        }

        if (scheduler != null && scheduler.optimizer() != optimizer) {
            throw new IllegalArgumentException("The scheduler schedules another optimizer");
        }

        var builder = Trainer.<SampleBatch>builder(net)
                .optimizer(optimizer)
                .scheduler(scheduler)
                .step(step(loss))
                .epochs(epochs)
                .callback(new ProgressLogger());
        if (checkpoint != null) {
            builder.callback(new Callback() {
                @Override
                public void onEpochEnd(TrainContext context) {
                    save(String.format("%s-%d.safetensors", checkpoint, context.epoch() + 1));
                }
            });
        }

        train(); // training mode
        try (var trainer = builder.build()) {
            trainer.fit(train, test, metrics);
        }
    }

    /** The training step, which applies the data type and the preprocessing of this model. */
    private TrainStep<SampleBatch> step(Loss loss) {
        return new TrainStep<>() {
            @Override
            public Tensor loss(TrainContext context, SampleBatch batch) {
                return loss.apply(net.apply(prepare(batch.data())), batch.target());
            }

            @Override
            public Tensor evaluate(TrainContext context, SampleBatch batch, Metric[] metrics) {
                Tensor output;
                Tensor error;
                var scope = new AutoScope();
                Tensor.push(scope);
                try {
                    output = net.apply(prepare(batch.data()));
                    error = loss.apply(output, batch.target());
                    output.detachFromScopes();
                    error.detachFromScopes();
                } finally {
                    Tensor.pop();
                }

                // Outside the scope, as metrics keep tensors across batches.
                try (output) {
                    for (var metric : metrics) {
                        metric.update(output, batch.target());
                    }
                }
                return error;
            }
        };
    }

    /** Converts and preprocesses the data, within an AutoScope that releases the result. */
    private Tensor prepare(Tensor data) {
        if (dtype != null) data = data.to(device, dtype);
        return transform == null ? data : transform.apply(data);
    }

    /**
     * Evaluates the model accuracy on a test dataset.
     * @param dataset the test dataset.
     * @param metrics the evaluation metrics.
     * @return the accuracy.
     */
    public Map<String, Double> eval(Dataset dataset, Metric... metrics) {
        eval(); // evaluation mode
        try (var guard = Tensor.noGradGuard()) {
        for (SampleBatch batch : dataset) {
            Tensor batchData = batch.data();
            Tensor batchTarget = batch.target();
            Tensor data = null;
            Tensor target = null;
            Tensor output = null;
            try {
                data = device == null ? batchData : (dtype == null ? batchData.to(device) : batchData.to(device, dtype));
                target = device == null ? batchTarget : batchTarget.to(device);

                if (transform != null) {
                    Tensor transformed = transform.apply(data);
                    if (data != batchData) {
                        data.close();
                    }
                    data = transformed;
                }

                output = net.apply(data);
                for (var metric : metrics) {
                    metric.update(output, target);
                }
            } finally {
                if (output != null) output.close();
                if (data != null && data != batchData) data.close();
                if (target != null && target != batchTarget) target.close();
                batch.close();
            }
        }
        } // end noGradGuard

        Map<String, Double> map = new TreeMap<>();
        for (var metric : metrics) {
            map.put(metric.name(), metric.compute());
        }
        return map;
    }
}
