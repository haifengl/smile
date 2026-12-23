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
package smile.deep.train;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import smile.deep.Loss;
import smile.deep.Optimizer;
import smile.deep.Torch;
import smile.deep.data.Batch;
import smile.deep.data.BatchDataset;
import smile.deep.data.DataLoaderState;
import smile.deep.data.Resumable;
import smile.deep.layer.Layer;
import smile.deep.metric.Metric;
import smile.deep.metric.MetricCollection;
import smile.deep.amp.AmpMode;
import smile.deep.amp.Autocast;
import smile.deep.amp.GradScaler;
import smile.deep.optim.GradClip;
import smile.deep.optim.LBFGS;
import smile.deep.optim.ModelEma;
import smile.deep.optim.OptimizerState;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.optim.lr.ReduceLROnPlateau;
import smile.deep.optim.lr.StepUnit;
import smile.util.AutoScope;
import smile.deep.tensor.Device;
import smile.deep.tensor.DeviceType;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * The training loop, with gradient accumulation and clipping, an exponential
 * moving average of the weights, evaluation, callbacks and checkpoints from
 * which a run can resume.
 *
 * <pre>{@code
 * try (var trainer = Trainer.<SampleBatch>builder(model)
 *         .optimizer(optimizer)
 *         .loss(Loss.crossEntropy())
 *         .epochs(10)
 *         .checkpointDir(Path.of("checkpoints"))
 *         .callback(new ProgressLogger())
 *         .callback(new EarlyStopping("loss", 3, 0))
 *         .build()) {
 *     trainer.fit(train, validation, new Accuracy());
 * }
 * }</pre>
 *
 * <p>Put the model on its device before creating the optimizer: the trainer
 * moves each batch there. A trainer runs {@link #fit} once, and doesn't close
 * the model, the optimizer or the data.
 *
 * <p>The loss stays on the device and is read only every {@code logEvery}
 * steps and at checkpoints.
 *
 * @param <B> the batch type.
 *
 * @author Haifeng Li
 */
public final class Trainer<B extends Batch> implements AutoCloseable {
    private static final int SCHEMA = 1;

    private final Builder<B> config;
    private final Layer model;
    private final Optimizer optimizer;
    private final LRScheduler scheduler;
    private final TrainStep<B> trainStep;
    private final List<Callback> callbacks;
    private final ModelEma ema;
    private final GradScaler scaler;
    private final Context context = new Context();
    private Metric[] metrics = new Metric[0];
    private Path resumeFrom;
    private boolean used;
    private long step;
    private int epoch;
    /** The loss since the last log: a tensor on the device plus a part on the host. */
    private Tensor lossSum;
    private double hostLoss;
    private long lossCount;
    private final List<Double> losses = new ArrayList<>();
    private final List<Map<String, Double>> evaluations = new ArrayList<>();
    /** The position of the training data after the batches taken so far. */
    private DataLoaderState position;

    private Trainer(Builder<B> builder) {
        this.config = builder;
        this.model = builder.model;
        this.optimizer = builder.optimizer;
        this.scheduler = builder.scheduler;
        this.trainStep = builder.step;
        this.callbacks = List.copyOf(builder.callbacks);
        this.scaler = builder.amp == AmpMode.FP16 ? new GradScaler() : null;
        this.ema = builder.emaDecay < 0 ? null : new ModelEma(model, builder.emaDecay, builder.emaTau);
    }

    /**
     * Returns a builder.
     *
     * @param model the model to train.
     * @param <B> the batch type.
     * @return the builder.
     */
    public static <B extends Batch> Builder<B> builder(Layer model) {
        return new Builder<>(model);
    }

    /**
     * Returns the average of the weights.
     * @return the average, or null without {@link Builder#ema}.
     */
    public ModelEma ema() {
        return ema;
    }

    /**
     * Makes {@link #fit} continue from a checkpoint of a trainer that was
     * configured the same way. The model, optimizer, scheduler, average,
     * callbacks, random number generators of LibTorch and the position in the
     * training data are restored.
     *
     * @param checkpoint a {@code step-<n>} directory, or the checkpoint
     *                   directory for the latest one.
     */
    public void resume(Path checkpoint) {
        this.resumeFrom = TrainingState.resolve(checkpoint);
    }

    /**
     * Trains the model.
     *
     * @param train the training data.
     * @param validation the validation data, or null for no evaluation.
     * @param metrics the metrics to evaluate on the validation data.
     * @return the result.
     */
    public FitResult fit(BatchDataset<B> train, BatchDataset<B> validation, Metric... metrics) {
        Objects.requireNonNull(train);
        if (used) throw new IllegalStateException("A trainer can only fit once");
        if (validation == null && metrics.length > 0) {
            throw new IllegalArgumentException("Metrics are provided without validation data");
        }
        if (scheduler instanceof ReduceLROnPlateau && validation == null) {
            throw new IllegalArgumentException("ReduceLROnPlateau needs validation data");
        }
        if (config.checkpointDir != null && train == validation && train instanceof Resumable) {
            throw new IllegalArgumentException("Evaluating the training data would lose its position in checkpoints");
        }
        used = true;
        this.metrics = metrics.clone();

        boolean deterministic = config.deterministic && Torch.isDeterministic();
        try {
            if (config.deterministic) Torch.useDeterministicAlgorithms(true);
            if (resumeFrom != null) {
                restore(train);
            } else if (config.seed != null) {
                Torch.manualSeed(config.seed);
            }
            return run(train, validation);
        } catch (RuntimeException ex) {
            callbacks.forEach(c -> c.onException(context, ex));
            throw ex;
        } finally {
            if (lossSum != null) lossSum.close();
            lossSum = null;
            if (config.deterministic) Torch.useDeterministicAlgorithms(deterministic);
        }
    }

    private FitResult run(BatchDataset<B> train, BatchDataset<B> validation) {
        model.train();
        optimizer.zeroGrad();
        callbacks.forEach(c -> c.onFitStart(context));

        boolean stop = false;
        boolean stoppedEarly = false;
        while (!stop && epoch < config.epochs && step < config.maxSteps) {
            callbacks.forEach(c -> c.onEpochStart(context));
            Iterator<B> batches = train.iterator();
            if (!batches.hasNext()) throw new IllegalStateException("The training data has no batch");

            int pending = 0;
            boolean evaluated = false;
            boolean saved = false;
            boolean evaluationDue = false;
            boolean checkpointDue = false;
            boolean epochDone = false;
            while (!stop && !epochDone) {
                B batch = batches.next();
                if (train instanceof Resumable data) position = data.state();
                pending++;
                epochDone = !batches.hasNext();
                boolean update = pending == config.accumulate || epochDone;
                boolean applied = trainOn(batch, update);
                if (!update) continue;

                pending = 0;
                step++;
                if (applied && scheduler != null && scheduler.unit() == StepUnit.BATCH) scheduler.step();
                if (step % config.logEvery == 0) log();

                evaluationDue |= config.evalUnit == StepUnit.BATCH && step % config.evalEvery == 0;
                checkpointDue |= config.checkpointUnit == StepUnit.BATCH && step % config.checkpointEvery == 0;
                evaluated = false;
                saved = false;
                // At the end of an epoch, these happen below.
                if (!epochDone && evaluationDue) {
                    evaluateNow(validation);
                    evaluationDue = false;
                    evaluated = true;
                }
                stoppedEarly = callbacks.stream().anyMatch(Callback::requestStop);
                stop = stoppedEarly || step >= config.maxSteps;
                if (!epochDone && checkpointDue) {
                    save(true);
                    checkpointDue = false;
                    saved = true;
                }
            }

            if (epochDone) {
                callbacks.forEach(c -> c.onEpochEnd(context));
                boolean due = evaluationDue
                        || (config.evalUnit == StepUnit.EPOCH && (epoch + 1) % config.evalEvery == 0);
                if (due || (stop && !evaluated)) evaluateNow(validation);
                if (scheduler != null && scheduler.unit() == StepUnit.EPOCH
                        && !(scheduler instanceof ReduceLROnPlateau)) {
                    scheduler.step();
                }
                stoppedEarly = callbacks.stream().anyMatch(Callback::requestStop);
                stop = stoppedEarly || step >= config.maxSteps;
                epoch++;
                if (checkpointDue || stop || epoch == config.epochs
                        || (config.checkpointUnit == StepUnit.EPOCH && epoch % config.checkpointEvery == 0)) {
                    save(false);
                }
            } else {
                // Stopped in the middle of the epoch. The checkpoint comes after
                // the evaluation, whose effects it has to include.
                if (!evaluated) {
                    evaluateNow(validation);
                    saved = false;
                }
                if (!saved) save(true);
            }
        }

        var result = new FitResult(step, epoch, Collections.unmodifiableList(losses),
                Collections.unmodifiableList(evaluations), stoppedEarly);
        callbacks.forEach(c -> c.onFitEnd(context, result));
        return result;
    }

    /** Runs the forward and backward pass of a batch, and the optimizer if it is due. */
    @SuppressWarnings("unchecked")
    private boolean trainOn(B batch, boolean update) {
        boolean applied = update;
        try (batch; B placed = (B) batch.to(context.device(), true)) {
            AutoScope scope = new AutoScope();
            Tensor.push(scope);
            try {
                if (optimizer instanceof LBFGS) {
                    // LBFGS evaluates the closure several times, and reads the loss.
                    Tensor[] last = new Tensor[1];
                    hostLoss += optimizer.step(() -> {
                        optimizer.zeroGrad();
                        Tensor loss = loss(placed);
                        loss.backward();
                        clip();
                        last[0] = loss.detach();
                        return loss;
                    });
                    lossCount++;
                    callbacks.forEach(c -> c.onBatchEnd(context, last[0]));
                    optimizer.zeroGrad();
                    if (ema != null) ema.update(model);
                } else {
                    Tensor loss = loss(placed);
                    Tensor share = config.accumulate == 1 ? loss : loss.mul(1.0f / config.accumulate);
                    (scaler == null ? share : scaler.scale(share)).backward();

                    Tensor value = loss.detach();
                    Tensor sum = lossSum == null ? value.detach() : lossSum.add(value);
                    sum.detachFromScopes();
                    if (lossSum != null) lossSum.close();
                    lossSum = sum;
                    lossCount++;
                    callbacks.forEach(c -> c.onBatchEnd(context, value));

                    if (update) {
                        if (scaler != null) scaler.unscale(optimizer);
                        clip();
                        if (scaler == null) {
                            optimizer.step();
                        } else {
                            applied = scaler.step(optimizer);
                            scaler.update();
                        }
                        optimizer.zeroGrad();
                        if (applied && ema != null) ema.update(model);
                    }
                }
            } finally {
                Tensor.pop();
            }
        }
        return applied;
    }

    /** The mixed precision region of a forward pass, or null for full precision. */
    private Autocast autocast() {
        if (config.amp == AmpMode.OFF) return null;
        return Autocast.enable(context.device().type(),
                config.amp == AmpMode.BF16 ? ScalarType.BFloat16 : ScalarType.Half);
    }

    private Tensor loss(B batch) {
        try (Autocast autocast = autocast()) {
            return trainStep.loss(context, batch);
        }
    }

    private void clip() {
        if (config.gradClipNorm > 0) {
            var parameters = model.parameters();
            try {
                GradClip.clipNorm(parameters, config.gradClipNorm, 2.0, false).close();
            } finally {
                parameters.forEach(Tensor::close);
            }
        }
    }

    /** The sum of the loss since the last log, which synchronizes with the device. */
    private double lossSoFar() {
        return hostLoss + (lossSum == null ? 0 : lossSum.doubleValue());
    }

    private void log() {
        double mean = lossSoFar() / lossCount;
        if (lossSum != null) lossSum.close();
        lossSum = null;
        hostLoss = 0;
        lossCount = 0;
        losses.add(mean);
        callbacks.forEach(c -> c.onLog(context, mean));
    }

    private void evaluateNow(BatchDataset<B> validation) {
        if (validation == null) return;
        boolean applied = false;
        try {
            if (ema != null) {
                ema.apply(model);
                applied = true;
            }
            var results = Collections.unmodifiableMap(measure(validation, metrics));
            evaluations.add(results);
            if (scheduler instanceof ReduceLROnPlateau) {
                Double loss = results.get("loss");
                if (loss == null) throw new IllegalStateException("ReduceLROnPlateau needs TrainStep.evaluate to return the loss");
                scheduler.step(loss);
            }
            callbacks.forEach(c -> c.onEvalEnd(context, results));
        } finally {
            if (applied) ema.restore(model);
        }
    }

    /**
     * Evaluates the model, with its current weights, on a dataset.
     *
     * @param data the data.
     * @param metrics the metrics, which are reset first.
     * @return the metrics by name, and the "loss": the mean over the batches.
     */
    public Map<String, Double> evaluate(BatchDataset<B> data, Metric... metrics) {
        return measure(data, metrics);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Double> measure(BatchDataset<B> data, Metric[] metrics) {
        boolean training = model.isTraining();
        model.eval();
        for (Metric metric : metrics) metric.reset();
        double total = 0;
        long count = 0;
        Tensor sum = null;
        try (var guard = Tensor.noGradGuard()) {
            for (B batch : data) {
                try (batch; B placed = (B) batch.to(context.device(), true);
                     Autocast autocast = autocast();
                     Tensor loss = trainStep.evaluate(context, placed, metrics)) {
                    if (loss == null) continue;
                    Tensor next = sum == null ? loss.detach() : sum.add(loss);
                    if (sum != null) sum.close();
                    sum = next;
                    count++;
                }
            }
            if (sum != null) total = sum.doubleValue();
        } finally {
            if (sum != null) sum.close();
            if (training) model.train();
        }

        Map<String, Double> results = new TreeMap<>();
        for (Metric metric : metrics) results.putAll(metric.results());
        if (count > 0) results.put("loss", total / count);
        return results;
    }

    /** Returns whether larger is better for a result of the metrics, or null if none has it. */
    private static Boolean direction(String name, Metric[] metrics) {
        for (Metric metric : metrics) {
            if (metric instanceof MetricCollection collection) {
                Boolean higher = direction(name, collection.metrics().toArray(Metric[]::new));
                if (higher != null) return higher;
            } else if (metric.name().equals(name) || metric.results().containsKey(name)) {
                return metric.higherIsBetter();
            }
        }
        return null;
    }

    /** Writes a checkpoint, if there is a checkpoint directory. */
    private void save(boolean midEpoch) {
        if (config.checkpointDir == null) return;

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("schema", SCHEMA);
        state.put("libtorch", Torch.libtorchVersion());
        state.put("step", step);
        state.put("epoch", epoch);
        state.put("mid_epoch", midEpoch);
        state.put("loss_sum", Double.toString(lossSoFar()));
        state.put("loss_count", lossCount);
        if (position != null) {
            state.put("data", Map.of("seed", position.seed(), "size", position.size(),
                    "batch_size", position.batchSize(), "epoch", position.epoch(), "batch", position.batch()));
        }
        if (scheduler != null) state.put("scheduler", scheduler.state());
        if (scaler != null) state.put("scaler", scaler.state());
        List<Map<String, Object>> saved = new ArrayList<>();
        for (Callback callback : callbacks) {
            saved.add(Map.of("class", callback.getClass().getName(), "state", callback.state()));
        }
        state.put("callbacks", saved);

        Map<String, Map<String, Tensor>> files = new LinkedHashMap<>();
        try (AutoScope scope = new AutoScope()) {
            Map<String, Tensor> weights = model.weights();
            weights.values().forEach(scope::add);
            files.put(TrainingState.MODEL, weights);

            OptimizerState optimizerState = optimizer.state();
            optimizerState.tensors().values().forEach(scope::add);
            files.put(TrainingState.OPTIMIZER, optimizerState.tensors());
            state.put("optimizer", optimizerState.scalars());

            if (ema != null) {
                Map<String, Tensor> average = ema.state();
                average.values().forEach(scope::add);
                files.put(TrainingState.EMA, average);
                state.put("ema_updates", ema.updates());
            }

            Map<String, Tensor> rng = new LinkedHashMap<>();
            byte[] cpu = Torch.rngState(Device.CPU());
            rng.put("cpu", scope.add(Tensor.of(cpu, cpu.length)));
            if (context.device().type() == DeviceType.CUDA) {
                byte[] cuda = Torch.rngState(context.device());
                rng.put("cuda", scope.add(Tensor.of(cuda, cuda.length)));
            }
            files.put(TrainingState.RNG, rng);

            TrainingState.write(config.checkpointDir, step, files, state, config.keepLast);
        }
    }

    @SuppressWarnings("unchecked")
    private void restore(BatchDataset<B> train) {
        Map<String, Object> state = TrainingState.read(resumeFrom);
        if (number(state, "schema") != SCHEMA) {
            throw new IllegalArgumentException("Unsupported checkpoint schema " + state.get("schema"));
        }
        boolean midEpoch = (Boolean) state.get("mid_epoch");
        var data = (Map<String, Object>) state.get("data");
        if (data != null && train instanceof Resumable resumable) {
            resumable.restore(new DataLoaderState(number(data, "seed"), number(data, "size"),
                    (int) number(data, "batch_size"), number(data, "epoch"), number(data, "batch")));
        } else if (data != null || midEpoch) {
            throw new IllegalStateException(midEpoch && data == null
                    ? "The checkpoint is in the middle of an epoch of data that can't resume"
                    : "The checkpoint has a data position but the training data isn't Resumable");
        }

        var savedCallbacks = (List<Map<String, Object>>) state.get("callbacks");
        if (savedCallbacks.size() != callbacks.size()) {
            throw new IllegalArgumentException("The checkpoint has " + savedCallbacks.size() + " callbacks");
        }
        for (int i = 0; i < callbacks.size(); i++) {
            var saved = savedCallbacks.get(i);
            Callback callback = callbacks.get(i);
            if (!callback.getClass().getName().equals(saved.get("class"))) {
                throw new IllegalArgumentException("Callback " + i + " of the checkpoint is " + saved.get("class"));
            }
            var values = (Map<String, String>) saved.get("state");
            if (!values.isEmpty()) callback.loadState(values);
        }

        try (AutoScope scope = new AutoScope()) {
            Map<String, Tensor> weights = TrainingState.readTensors(resumeFrom.resolve(TrainingState.MODEL));
            weights.values().forEach(scope::add);
            model.loadWeights(weights, true);

            Map<String, Tensor> slots = TrainingState.readTensors(resumeFrom.resolve(TrainingState.OPTIMIZER));
            slots.values().forEach(scope::add);
            optimizer.loadState(new OptimizerState(slots, (Map<String, String>) state.get("optimizer")));

            if ((scheduler == null) != (state.get("scheduler") == null)) {
                throw new IllegalArgumentException("The trainer and the checkpoint differ in having a scheduler");
            }
            if (scheduler != null) scheduler.loadState((Map<String, String>) state.get("scheduler"));

            if ((scaler == null) != (state.get("scaler") == null)) {
                throw new IllegalArgumentException("The trainer and the checkpoint differ in using FP16");
            }
            if (scaler != null) scaler.loadState((Map<String, String>) state.get("scaler"));

            if ((ema == null) != (state.get("ema_updates") == null)) {
                throw new IllegalArgumentException("The trainer and the checkpoint differ in having EMA");
            }
            if (ema != null) {
                Map<String, Tensor> average = TrainingState.readTensors(resumeFrom.resolve(TrainingState.EMA));
                average.values().forEach(scope::add);
                ema.loadState(average, number(state, "ema_updates"));
            }

            Map<String, Tensor> rng = TrainingState.readTensors(resumeFrom.resolve(TrainingState.RNG));
            rng.values().forEach(scope::add);
            Torch.setRngState(Device.CPU(), rng.get("cpu").byteArray());
            if (rng.containsKey("cuda") && context.device().type() == DeviceType.CUDA) {
                Torch.setRngState(context.device(), rng.get("cuda").byteArray());
            }
        }

        step = number(state, "step");
        epoch = (int) number(state, "epoch");
        hostLoss = Double.parseDouble((String) state.get("loss_sum"));
        lossCount = number(state, "loss_count");
    }

    private static long number(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }

    /** Releases the average of the weights. */
    @Override
    public void close() {
        if (ema != null) ema.close();
    }

    /** The view of the trainer given to steps and callbacks. */
    private final class Context implements TrainContext {
        private Device device;

        @Override
        public Layer model() {
            return model;
        }

        @Override
        public Optimizer optimizer() {
            return optimizer;
        }

        @Override
        public LRScheduler scheduler() {
            return scheduler;
        }

        @Override
        public long step() {
            return step;
        }

        @Override
        public int epoch() {
            return epoch;
        }

        @Override
        public Device device() {
            if (device == null) {
                var parameters = model.parameters();
                device = parameters.isEmpty() ? Device.CPU() : parameters.getFirst().device();
                parameters.forEach(Tensor::close);
            }
            return device;
        }

        @Override
        public boolean higherIsBetter(String name) {
            if (name.equals("loss")) return false;
            Boolean higher = direction(name, metrics);
            if (higher != null) return higher;
            throw new IllegalArgumentException("No metric named " + name);
        }
    }

    /**
     * The builder of a trainer.
     *
     * @param <B> the batch type.
     */
    public static final class Builder<B extends Batch> {
        private final Layer model;
        private final List<Callback> callbacks = new ArrayList<>();
        private Optimizer optimizer;
        private LRScheduler scheduler;
        private TrainStep<B> step;
        private int epochs = 0;
        private long maxSteps = Long.MAX_VALUE;
        private int accumulate = 1;
        private AmpMode amp = AmpMode.OFF;
        private double gradClipNorm = 0;
        private double emaDecay = -1;
        private double emaTau = 0;
        private Long seed;
        private boolean deterministic;
        private int logEvery = 100;
        private long evalEvery = 1;
        private StepUnit evalUnit = StepUnit.EPOCH;
        private long checkpointEvery = 1;
        private StepUnit checkpointUnit = StepUnit.EPOCH;
        private Path checkpointDir;
        private int keepLast = 0;

        private Builder(Layer model) {
            this.model = Objects.requireNonNull(model);
        }

        /**
         * Sets the optimizer of the model parameters. Required.
         * @param optimizer the optimizer.
         * @return this builder.
         */
        public Builder<B> optimizer(Optimizer optimizer) {
            this.optimizer = optimizer;
            return this;
        }

        /**
         * Sets the learning rate scheduler. It is stepped per optimizer step or
         * epoch by its unit. {@code ReduceLROnPlateau} is stepped with the
         * validation loss after each evaluation.
         * @param scheduler a scheduler of the optimizer.
         * @return this builder.
         */
        public Builder<B> scheduler(LRScheduler scheduler) {
            this.scheduler = scheduler;
            return this;
        }

        /**
         * Trains on {@code SampleBatch}es with the loss of the model output and
         * the target.
         * @param loss the loss function.
         * @return this builder.
         */
        public Builder<B> loss(Loss loss) {
            this.step = new SupervisedStep<>(Objects.requireNonNull(loss));
            return this;
        }

        /**
         * Sets how the loss of a batch is computed, instead of {@link #loss}.
         * @param step the training step.
         * @return this builder.
         */
        public Builder<B> step(TrainStep<B> step) {
            this.step = step;
            return this;
        }

        /**
         * Sets the number of passes over the training data.
         * @param epochs the number of epochs.
         * @return this builder.
         */
        public Builder<B> epochs(int epochs) {
            if (epochs <= 0) throw new IllegalArgumentException("epochs must be positive: " + epochs);
            this.epochs = epochs;
            return this;
        }

        /**
         * Stops after a number of optimizer steps.
         * @param maxSteps the number of steps.
         * @return this builder.
         */
        public Builder<B> maxSteps(long maxSteps) {
            if (maxSteps <= 0) throw new IllegalArgumentException("maxSteps must be positive: " + maxSteps);
            this.maxSteps = maxSteps;
            return this;
        }

        /**
         * Trains in mixed precision. The forward pass and the loss run under
         * {@link Autocast}, and FP16 also scales the gradients, skipping the
         * optimizer step (and the scheduler and the average) when they overflow.
         * The parameters stay in FP32.
         * @param mode the mixed precision.
         * @return this builder.
         */
        public Builder<B> amp(AmpMode mode) {
            this.amp = Objects.requireNonNull(mode);
            return this;
        }

        /**
         * Accumulates the gradients of several mini-batches per optimizer step,
         * with the loss divided by that number. The last step of an epoch may
         * have fewer batches, and is then smaller.
         * @param batches the number of mini-batches per step.
         * @return this builder.
         */
        public Builder<B> accumulate(int batches) {
            if (batches <= 0) throw new IllegalArgumentException("batches must be positive: " + batches);
            this.accumulate = batches;
            return this;
        }

        /**
         * Clips the L2 norm of the gradients before each step.
         * @param maxNorm the largest norm.
         * @return this builder.
         */
        public Builder<B> gradClipNorm(double maxNorm) {
            if (!(maxNorm > 0)) throw new IllegalArgumentException("maxNorm must be positive: " + maxNorm);
            this.gradClipNorm = maxNorm;
            return this;
        }

        /**
         * Keeps an exponential moving average of the weights, which is what
         * gets evaluated. See {@code ModelEma}.
         * @param decay the decay.
         * @param tau the warm-up of the decay, or 0 for none.
         * @return this builder.
         */
        public Builder<B> ema(double decay, double tau) {
            if (!(decay >= 0 && decay <= 1)) throw new IllegalArgumentException("decay must be in [0, 1]: " + decay);
            this.emaDecay = decay;
            this.emaTau = tau;
            return this;
        }

        /**
         * Seeds the LibTorch random number generators when training starts.
         * The shuffling seed is that of the data.
         * @param seed the seed.
         * @return this builder.
         */
        public Builder<B> seed(long seed) {
            this.seed = seed;
            return this;
        }

        /**
         * Uses deterministic algorithms during {@link #fit}.
         * @param deterministic true for deterministic algorithms.
         * @return this builder.
         */
        public Builder<B> deterministic(boolean deterministic) {
            this.deterministic = deterministic;
            return this;
        }

        /**
         * Sets how often the loss is read and logged. The default is 100.
         * @param steps the number of optimizer steps.
         * @return this builder.
         */
        public Builder<B> logEvery(int steps) {
            if (steps <= 0) throw new IllegalArgumentException("steps must be positive: " + steps);
            this.logEvery = steps;
            return this;
        }

        /**
         * Sets how often to evaluate the validation data. The default is after
         * each epoch.
         * @param n the interval.
         * @param unit optimizer steps or epochs.
         * @return this builder.
         */
        public Builder<B> evalEvery(long n, StepUnit unit) {
            if (n <= 0) throw new IllegalArgumentException("interval must be positive: " + n);
            this.evalEvery = n;
            this.evalUnit = Objects.requireNonNull(unit);
            return this;
        }

        /**
         * Sets the directory of the checkpoints from which training can resume.
         * @param directory the directory.
         * @return this builder.
         */
        public Builder<B> checkpointDir(Path directory) {
            this.checkpointDir = directory;
            return this;
        }

        /**
         * Sets how often to write a checkpoint. The default is after each epoch.
         * One is also written when training ends.
         * @param n the interval.
         * @param unit optimizer steps or epochs.
         * @return this builder.
         */
        public Builder<B> checkpointEvery(long n, StepUnit unit) {
            if (n <= 0) throw new IllegalArgumentException("interval must be positive: " + n);
            this.checkpointEvery = n;
            this.checkpointUnit = Objects.requireNonNull(unit);
            return this;
        }

        /**
         * Deletes all but the newest checkpoints. The default keeps all.
         * @param n the number to keep, or 0 for all.
         * @return this builder.
         */
        public Builder<B> keepLast(int n) {
            if (n < 0) throw new IllegalArgumentException("keepLast must not be negative: " + n);
            this.keepLast = n;
            return this;
        }

        /**
         * Adds a callback. Callbacks are called in the order they are added.
         * @param callback the callback.
         * @return this builder.
         */
        public Builder<B> callback(Callback callback) {
            callbacks.add(Objects.requireNonNull(callback));
            return this;
        }

        /**
         * Returns the trainer.
         * @return the trainer.
         */
        public Trainer<B> build() {
            if (optimizer == null) throw new IllegalStateException("No optimizer");
            if (step == null) throw new IllegalStateException("Neither a loss nor a training step");
            if (epochs == 0) {
                if (maxSteps == Long.MAX_VALUE) throw new IllegalStateException("Neither epochs nor maxSteps");
                epochs = Integer.MAX_VALUE;
            }
            if (scheduler != null && scheduler.optimizer() != optimizer) {
                throw new IllegalArgumentException("The scheduler schedules another optimizer");
            }
            if (optimizer instanceof LBFGS && amp == AmpMode.FP16) {
                throw new IllegalArgumentException("LBFGS doesn't support FP16");
            }
            if (optimizer instanceof LBFGS && accumulate > 1) {
                throw new IllegalArgumentException("LBFGS doesn't support gradient accumulation");
            }
            return new Trainer<>(this);
        }
    }
}
