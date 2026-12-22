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
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * The deep learning models.
 *
 * @author Haifeng Li
 */
public class Model implements Function<Tensor, Tensor> {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(Model.class);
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
     * Trains the model.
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

        train(); // training mode
        int batchIndex = 0;
        double lossValue = 0.0;
        for (int epoch = 1; epoch <= epochs; ++epoch) {
            // Iterate the data loader to yield batches from the dataset.
            for (SampleBatch batch : train) {
                Tensor batchData = batch.data();
                Tensor batchTarget = batch.target();
                Tensor data = null;
                Tensor target = null;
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

                    Tensor input = data;
                    Tensor expected = target;
                    // The optimizer may evaluate the closure more than once, e.g. LBFGS.
                    lossValue += optimizer.step(() -> {
                        optimizer.zeroGrad();
                        try (Tensor prediction = net.apply(input)) {
                            Tensor error = loss.apply(prediction, expected);
                            error.backward();
                            return error;
                        }
                    });
                } finally {
                    if (data != null && data != batchData) data.close();
                    if (target != null && target != batchTarget) target.close();
                    batch.close();
                }

                ++batchIndex;
                if (scheduler != null && scheduler.unit() == StepUnit.BATCH) {
                    scheduler.step();
                }

                if (batchIndex % 100 == 0) {
                    String msg = String.format("Epoch: %d | Batch: %d | Loss: %.4f", epoch, batchIndex, lossValue / 100);
                    if (scheduler != null) {
                        msg += String.format(" | LR: %.5f", optimizer.learningRates()[0]);
                    }

                    if (test != null && batchIndex % 1000 == 0) {
                        Map<String, Double> result = eval(test, metrics);
                        StringBuilder sb = new StringBuilder(msg);
                        train(); // return to training mode
                        for (var metric : metrics) {
                            String name = metric.name();
                            sb.append(String.format(" | %s: %.2f%%", name, 100 * result.get(name)));
                            metric.reset();
                        }
                        msg = sb.toString();
                    }

                    logger.info(msg);
                    lossValue = 0.0;
                    free();
                }
            }

            // Output the validation metrics.
            if (test != null) {
                String msg = String.format("Epoch: %d | Batch: %d", epoch, batchIndex);
                Map<String, Double> result = eval(test, metrics);
                StringBuilder sb = new StringBuilder(msg);
                train(); // return to training mode
                for (var metric : metrics) {
                    String name = metric.name();
                    sb.append(String.format(" | %s: %.2f%%", name, 100 * result.get(name)));
                    metric.reset();
                }
                msg = sb.toString();
                logger.info(msg);
            }

            if (scheduler != null && scheduler.unit() == StepUnit.EPOCH) {
                scheduler.step();
            }

            if (checkpoint != null) {
                save(String.format("%s-%d.safetensors", checkpoint, epoch));
            }
            free();
        }
    }

    /**
     * Free up tensors that was not managed by AutoScope.
     * For example, SequentialBlock doesn't release input
     * in case that it is used again in ResNet. */
    private void free() {
        System.gc();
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
