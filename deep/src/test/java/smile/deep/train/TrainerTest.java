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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.CUDA;
import smile.deep.Dataset;
import smile.deep.Loss;
import smile.deep.Optimizer;
import smile.deep.SampleBatch;
import smile.deep.Torch;
import smile.deep.data.Batch;
import smile.deep.data.BatchDataset;
import smile.deep.data.DataLoader;
import smile.deep.data.SampleSource;
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.metric.Accuracy;
import smile.deep.metric.IoU;
import smile.deep.metric.MetricCollection;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.amp.AmpMode;
import smile.deep.optim.lr.ReduceLROnPlateau;
import smile.deep.optim.lr.StepUnit;
import smile.deep.tensor.Device;
import smile.deep.tensor.LeakAssert;
import smile.deep.tensor.Tensor;
import smile.math.MathEx;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The training loop: accumulation, evaluation, stopping, checkpoints and resume.
 *
 * @author Haifeng Li
 */
public class TrainerTest {
    private static SequentialBlock net(long seed) {
        Torch.manualSeed(seed);
        return new SequentialBlock(Layer.relu(4, 16, 0.3), Layer.batchNorm1d(16), Layer.logSoftmax(16, 2));
    }

    /** 40 samples in batches of 4; the class is whether the features sum to a positive value. */
    private static Dataset data(long seed) {
        return data(seed, 4);
    }

    private static Dataset data(long seed, int batch) {
        float[][] x = new float[40][4];
        int[] y = new int[40];
        var random = new java.util.Random(1);
        for (int i = 0; i < x.length; i++) {
            float sum = 0;
            for (int j = 0; j < 4; j++) {
                x[i][j] = (float) random.nextGaussian();
                sum += x[i][j];
            }
            y[i] = sum > 0 ? 1 : 0;
        }
        MathEx.setSeed(seed);
        return Dataset.of(x, y, batch);
    }

    private static List<Float> weights(SequentialBlock net) {
        var values = new ArrayList<Float>();
        var weights = net.weights();
        weights.forEach((name, t) -> {
            try (t; var copy = t.to(Device.CPU(), smile.deep.tensor.ScalarType.Float)) {
                for (float v : copy.floatArray()) values.add(v);
            }
        });
        return values;
    }

    /** Fails the run after a number of steps. */
    private static final class Kill implements Callback {
        long at = Long.MAX_VALUE;

        @Override
        public void onBatchEnd(TrainContext context, Tensor loss) {
            if (context.step() >= at) throw new IllegalStateException("killed");
        }
    }

    private static final class Run implements AutoCloseable {
        final SequentialBlock net;
        final Optimizer optimizer;
        final Trainer<SampleBatch> trainer;
        final Kill kill = new Kill();

        Run(long seed, Path checkpoints) {
            this(seed, checkpoints, Device.CPU());
        }

        Run(long seed, Path checkpoints, Device device) {
            this(seed, checkpoints, device, AmpMode.OFF);
        }

        Run(long seed, Path checkpoints, Device device, AmpMode amp) {
            net = net(seed);
            net.to(device);
            optimizer = Optimizer.adamW(net, 0.05).build();
            trainer = Trainer.<SampleBatch>builder(net)
                    .optimizer(optimizer)
                    .scheduler(LRScheduler.warmupCosine(optimizer, 5, 40, 0.1))
                    .loss(Loss.nll())
                    .epochs(6)
                    .accumulate(2)
                    .amp(amp)
                    .gradClipNorm(1.0)
                    .ema(0.9, 10)
                    .seed(42)
                    .deterministic(!device.isCUDA())
                    .logEvery(3)
                    .checkpointDir(checkpoints)
                    .checkpointEvery(7, StepUnit.BATCH)
                    .callback(new EarlyStopping("loss", 100, 0))
                    .callback(kill)
                    .build();
        }

        @Override
        public void close() {
            trainer.close();
            optimizer.close();
        }
    }

    @Test
    public void testKilledRunResumesTheSameLossCurve(@TempDir Path dir) {
        verifyResume(dir, Device.CPU(), AmpMode.OFF, 1E-6);
    }

    @Test
    public void testKilledRunResumesOnCuda(@TempDir Path dir) {
        assumeTrue(CUDA.isAvailable());
        // The dropout masks come from the CUDA generator, which the checkpoint restores.
        verifyResume(dir, Device.CUDA(), AmpMode.OFF, 1E-4);
    }

    @Test
    public void testKilledFp16RunResumesWithItsGradientScale(@TempDir Path dir) {
        verifyResume(dir, Device.CPU(), AmpMode.FP16, 1E-6);
    }

    @Test
    public void testKilledFp16RunResumesOnCuda(@TempDir Path dir) {
        assumeTrue(CUDA.isAvailable());
        verifyResume(dir, Device.CUDA(), AmpMode.FP16, 1E-3);
    }

    private static void verifyResume(Path dir, Device device, AmpMode amp, double tolerance) {
        FitResult whole;
        List<Float> expected;
        try (var run = new Run(1, dir.resolve("whole"), device, amp); var train = data(2); var test = data(2)) {
            whole = run.trainer.fit(train, test, new Accuracy());
            expected = weights(run.net);
        }
        // 10 batches per epoch and 2 per step: 30 steps, logged every 3.
        assertEquals(30, whole.steps());
        assertEquals(6, whole.epochs());
        assertEquals(10, whole.losses().size());
        assertEquals(6, whole.evaluations().size());
        assertFalse(whole.stoppedEarly());

        Path checkpoints = dir.resolve("killed");
        try (var run = new Run(1, checkpoints, device, amp); var train = data(2); var test = data(2)) {
            run.kill.at = 16;   // after the checkpoint of step 14, in the middle of an epoch
            assertThrows(IllegalStateException.class, () -> run.trainer.fit(train, test, new Accuracy()));
        }

        // Another initialization and shuffling seed: everything comes from the checkpoint.
        try (var run = new Run(7, checkpoints, device, amp); var train = data(8); var test = data(8)) {
            run.trainer.resume(checkpoints);
            var rest = run.trainer.fit(train, test, new Accuracy());
            assertEquals(30, rest.steps());
            var tail = whole.losses().subList(whole.losses().size() - rest.losses().size(), whole.losses().size());
            assertEquals(6, rest.losses().size());
            for (int i = 0; i < tail.size(); i++) {
                assertEquals(tail.get(i), rest.losses().get(i), tolerance, "loss " + i);
            }
            assertEquals(whole.evaluations().getLast().get("loss"), rest.evaluations().getLast().get("loss"), tolerance);
            var actual = weights(run.net);
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i), actual.get(i), tolerance, "weight " + i);
            }
        }
    }

    @Test
    public void testLearnsAndEvaluates() {
        var net = net(1);
        try (var optimizer = Optimizer.adam(net, 0.05).build(); var train = data(2);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll()).epochs(20).build()) {
            trainer.fit(train, null);
            var results = trainer.evaluate(train, new Accuracy());
            assertTrue(results.get("Accuracy") > 0.9, results.toString());
            assertTrue(results.get("loss") < 0.3, results.toString());
            assertTrue(net.isTraining());
        }
    }

    @Test
    public void testEarlyStoppingAndBestModel(@TempDir Path dir) throws Exception {
        var net = net(1);
        Path best = dir.resolve("best.safetensors");
        try (var optimizer = Optimizer.sgd(net, 0.0).build(); var train = data(2); var test = data(2);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll()).epochs(50)
                     .callback(new EarlyStopping("Accuracy", 3, 0))
                     .callback(new ModelCheckpoint(best, "Accuracy"))
                     .build()) {
            var result = trainer.fit(train, test, new Accuracy());
            assertTrue(result.stoppedEarly());
            assertEquals(4, result.epochs());
            assertTrue(Files.size(best) > 0);
        }
    }

    @Test
    public void testEarlyStoppingOnOneValueOfAMultiValuedMetric() {
        var net = net(1);
        try (var optimizer = Optimizer.sgd(net, 0.0).build(); var train = data(2); var test = data(2);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll()).epochs(50)
                     .callback(new EarlyStopping("IoU[1]", 3, 0))
                     .build()) {
            var result = trainer.fit(train, test, new MetricCollection(new Accuracy(), new IoU(2)));
            assertTrue(result.stoppedEarly());
            // Three evaluations after the last improvement of that value, whatever the others did.
            var values = result.evaluations().stream().mapToDouble(r -> r.get("IoU[1]")).toArray();
            int best = 0;
            for (int k = 1; k < values.length; k++) {
                if (values[k] > values[best]) best = k;
            }
            assertEquals(best + 3, values.length - 1);
            var results = result.evaluations().getLast();
            assertTrue(results.keySet().containsAll(List.of("Accuracy", "IoU", "IoU[0]", "IoU[1]", "loss")),
                    results.toString());
        }
    }

    @Test
    public void testPlateauScheduler() {
        var net = net(1);
        try (var optimizer = Optimizer.sgd(net, 0.0).build(); var train = data(2); var test = data(2)) {
            var scheduler = ReduceLROnPlateau.builder(optimizer).build();
            try (var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).scheduler(scheduler)
                    .loss(Loss.nll()).epochs(2).build()) {
                assertThrows(IllegalArgumentException.class, () -> trainer.fit(train, null));
                trainer.fit(train, test);
            }
        }
    }

    @Test
    public void testMaxStepsStopsInTheMiddleOfAnEpochAndKeepsTheLastCheckpoints(@TempDir Path dir) throws Exception {
        var net = net(1);
        try (var optimizer = Optimizer.sgd(net, 0.1).build(); var train = data(2); var test = data(2);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll())
                     .maxSteps(25).checkpointDir(dir).checkpointEvery(5, StepUnit.BATCH).keepLast(2)
                     .build()) {
            var result = trainer.fit(train, test);
            assertEquals(25, result.steps());
            assertEquals(2, result.epochs());
            assertEquals(3, result.evaluations().size());
            assertEquals("step-25", Files.readString(dir.resolve("latest")));
            try (var files = Files.list(dir)) {
                assertEquals(List.of("latest", "step-20", "step-25"),
                        files.map(p -> p.getFileName().toString()).sorted().toList());
            }
        }

        // The data must be resumable to continue in the middle of an epoch.
        try (var optimizer = Optimizer.sgd(net, 0.1).build();
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll()).maxSteps(30).build()) {
            trainer.resume(dir);
            assertThrows(IllegalStateException.class, () -> trainer.fit(unresumable(), null));
        }
    }

    private static BatchDataset<SampleBatch> unresumable() {
        return new BatchDataset<>() {
            @Override public long size() { return 0; }
            @Override public void close() { }
            @Override public java.util.Iterator<SampleBatch> iterator() { return java.util.Collections.emptyIterator(); }
        };
    }

    /** A batch of inputs, which the custom step drives towards zero. */
    private record Inputs(Tensor x) implements Batch {
        @Override public Inputs to(Device device) { return new Inputs(x.to(device)); }
        @Override public void close() { x.close(); }
    }

    @Test
    public void testCustomStepAndBatch() {
        var net = new SequentialBlock(Layer.linear(4, 1));
        SampleSource<Integer> source = new SampleSource<>() {
            @Override public long size() { return 8; }
            @Override public Integer get(long index) { return (int) index; }
        };
        var loader = DataLoader.<Integer, Inputs>builder(source, rows -> new Inputs(Tensor.ones(rows.size(), 4)))
                .batchSize(4).build();
        TrainStep<Inputs> step = (context, batch) -> context.model().apply(batch.x()).pow(2).mean();
        try (var optimizer = Optimizer.sgd(net, 0.05).build(); loader;
             var trainer = Trainer.<Inputs>builder(net).optimizer(optimizer).step(step).epochs(20).logEvery(2).build()) {
            var losses = trainer.fit(loader, loader).losses();
            assertTrue(losses.getLast() < losses.getFirst() / 10, losses.toString());
        }
    }

    @Test
    public void testLbfgs() {
        Torch.manualSeed(1);
        var net = new SequentialBlock(Layer.logSoftmax(4, 2));
        // LBFGS needs the same loss function at every step: one full batch.
        try (var optimizer = Optimizer.lbfgs(net, 0.1).build(); var train = data(2, 40);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll())
                     .epochs(10).logEvery(5).build()) {
            var losses = trainer.fit(train, null).losses();
            assertTrue(losses.getLast() < losses.getFirst(), losses.toString());
        }
    }

    @Test
    public void testFitReleasesItsMemory() {
        var net = net(1);
        try (var optimizer = Optimizer.adam(net, 0.01).build(); var train = data(2); var test = data(3)) {
            LeakAssert.assertNoLeak(50, () -> {
                try (var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll())
                        .epochs(1).accumulate(2).gradClipNorm(1).ema(0.9, 0).build()) {
                    trainer.fit(train, test, new Accuracy());
                }
            });
        }
    }
}
