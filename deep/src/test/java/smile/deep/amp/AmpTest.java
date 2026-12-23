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
package smile.deep.amp;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import smile.deep.CUDA;
import smile.deep.Dataset;
import smile.deep.Loss;
import smile.deep.Optimizer;
import smile.deep.Torch;
import smile.deep.SampleBatch;
import smile.deep.layer.Layer;
import smile.deep.layer.LayerBlock;
import smile.deep.layer.LinearLayer;
import smile.deep.layer.SequentialBlock;
import smile.deep.metric.Accuracy;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.tensor.Device;
import smile.deep.tensor.DeviceType;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.deep.train.Trainer;
import smile.math.MathEx;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Autocast, gradient scaling and mixed precision training. The scaler sequence is checked
 * against PyTorch ({@code amp} in gen_parity.py).
 *
 * @author Haifeng Li
 */
public class AmpTest {
    @Test
    void autocastCastsInsideTheOutermostRegionOnly() {
        var linear = new LinearLayer(4, 3);
        Tensor x = Tensor.ones(2, 4);
        try (var outer = Autocast.enable(DeviceType.CPU, ScalarType.BFloat16)) {
            assertEquals(ScalarType.BFloat16, linear.forward(x).dtype());
            try (var inner = Autocast.enable(DeviceType.CPU, ScalarType.Half)) {
                assertEquals(ScalarType.Half, linear.forward(x).dtype());
            }
            assertEquals(ScalarType.BFloat16, linear.forward(x).dtype());
            assertTrue(Autocast.isEnabled(DeviceType.CPU));
        }
        assertFalse(Autocast.isEnabled(DeviceType.CPU));
        assertEquals(ScalarType.Float, linear.forward(x).dtype());
    }

    @Test
    void autocastRejectsFullPrecisionAndVirtualThreads() throws InterruptedException {
        assertThrows(IllegalArgumentException.class, () -> Autocast.enable(DeviceType.CPU, ScalarType.Float));
        var error = new AtomicReference<Throwable>();
        Thread.ofVirtual().start(() -> {
            try (var autocast = Autocast.enable(DeviceType.CPU, ScalarType.BFloat16)) {
                error.set(new AssertionError("enabled on a virtual thread"));
            } catch (IllegalStateException expected) {
                error.set(expected);
            }
        }).join();
        assertInstanceOf(IllegalStateException.class, error.get());
    }

    /** One parameter vector as a layer. */
    private static final class Vector extends LayerBlock {
        final Tensor w;

        Vector(Tensor value) {
            w = addParameter("w", value);
        }

        @Override
        public Tensor forward(Tensor input) {
            return w.mul(input);
        }
    }

    @Test
    void scalerMatchesPyTorchThroughOverflows() {
        verifyScaler(Device.CPU());
    }

    @Test
    void scalerMatchesPyTorchThroughOverflowsOnCuda() {
        assumeTrue(CUDA.isAvailable());
        verifyScaler(Device.CUDA());
    }

    private static Tensor row(Tensor matrix, int i) {
        return matrix.indexSelect(0, Tensor.of(new long[] {i}, 1).to(matrix.device())).flatten().copy();
    }

    private static void verifyScaler(Device device) {
        try (var fixtures = ParityFixtures.load("amp")) {
            var vector = new Vector(fixtures.get("w0").copy());
            vector.to(device);
            Tensor x = fixtures.get("x").to(device);
            var scaler = new GradScaler(1024, 2, 0.5, 3);
            var scales = fixtures.get("scales").floatArray();
            int skipped = 0;
            try (var optimizer = Optimizer.sgd(vector, 0.05).option("momentum", 0.9).build()) {
                for (int i = 0; i < 12; i++) {
                    optimizer.zeroGrad();
                    scaler.scale(vector.forward(row(x, i)).sum().pow(2)).backward();
                    if (!scaler.step(optimizer)) skipped++;
                    scaler.update();
                    assertEquals(scales[i], scaler.scale(), 0.0f, "scale after step " + i);
                    float[] expected = row(fixtures.get("weights"), i).floatArray();
                    float[] actual = vector.w.detach().to(Device.CPU()).copy().floatArray();
                    assertArrayEquals(expected, actual, 1E-5f, "weights after step " + i);
                }
            }
            assertEquals(2, skipped);

            var copy = new GradScaler(1024, 2, 0.5, 3);
            copy.loadState(scaler.state());
            assertEquals(scaler.state(), copy.state());
        }
    }

    @Test
    void scalerEnforcesItsOrderOfCalls() {
        var vector = new Vector(Tensor.ones(2));
        var scaler = new GradScaler();
        try (var optimizer = Optimizer.sgd(vector, 0.1).build()) {
            assertThrows(IllegalStateException.class, scaler::update);
            scaler.scale(vector.forward(Tensor.ones(2)).sum()).backward();
            scaler.unscale(optimizer);
            assertThrows(IllegalStateException.class, () -> scaler.unscale(optimizer));
            assertThrows(IllegalStateException.class, scaler::update);
            assertTrue(scaler.step(optimizer));
            scaler.update();
        }
    }

    /** Points of two features in four classes, by quadrant with a curved border. */
    private static Dataset quadrants(long seed, int n) {
        float[][] x = new float[n][2];
        int[] y = new int[n];
        var random = new java.util.Random(seed);
        for (int i = 0; i < n; i++) {
            x[i][0] = (float) random.nextGaussian();
            x[i][1] = (float) random.nextGaussian();
            y[i] = (x[i][0] > 0.3 * x[i][1] * x[i][1] - 0.2 ? 1 : 0) + (x[i][1] > 0 ? 2 : 0);
        }
        MathEx.setSeed(seed);
        return Dataset.of(x, y, 64);
    }

    private static double accuracy(AmpMode amp, Device device) {
        Torch.manualSeed(1);
        var net = new SequentialBlock(Layer.relu(2, 64), Layer.relu(64, 64), Layer.logSoftmax(64, 4));
        net.to(device);
        try (var optimizer = Optimizer.adam(net, 0.01).build();
             var train = quadrants(1, 2048); var test = quadrants(2, 4096);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer).loss(Loss.nll())
                     .amp(amp).epochs(15).build()) {
            trainer.fit(train, null);
            return trainer.evaluate(test, new Accuracy()).get("Accuracy");
        }
    }

    @ParameterizedTest
    @EnumSource(value = AmpMode.class, names = {"BF16", "FP16"})
    void mixedPrecisionTrainsAsWellAsFullPrecision(AmpMode amp) {
        double full = accuracy(AmpMode.OFF, Device.CPU());
        assertTrue(full > 0.95, "FP32 accuracy " + full);
        assertEquals(full, accuracy(amp, Device.CPU()), 0.005);
    }

    @ParameterizedTest
    @EnumSource(value = AmpMode.class, names = {"BF16", "FP16"})
    void mixedPrecisionTrainsAsWellAsFullPrecisionOnCuda(AmpMode amp) {
        assumeTrue(CUDA.isAvailable());
        double full = accuracy(AmpMode.OFF, Device.CUDA());
        assertEquals(full, accuracy(amp, Device.CUDA()), 0.005);
    }

    @Test
    void skippedStepsLeaveTheWeightsAndTheSchedulerAlone(@TempDir java.nio.file.Path dir) {
        var net = new Vector(Tensor.ones(4));
        var seen = new ArrayList<Float>();
        try (var optimizer = Optimizer.sgd(net, 0.1).build();
             var train = Dataset.of(new float[][] {{1}, {1}, {1}, {1}}, new int[] {0, 0, 0, 0}, 1);
             var trainer = Trainer.<SampleBatch>builder(net).optimizer(optimizer)
                     .scheduler(LRScheduler.warmupCosine(optimizer, 4, 8, 0.0))
                     .step((context, batch) -> {
                         seen.add(net.w.detach().floatArray()[0]);
                         Tensor loss = net.w.sum();
                         // The second batch overflows.
                         return context.step() == 1 ? loss.mul(Float.POSITIVE_INFINITY) : loss;
                     })
                     .amp(AmpMode.FP16).epochs(1).build()) {
            var rates = new ArrayList<Double>();
            trainer.fit(train, null);
            seen.add(net.w.detach().floatArray()[0]);
            rates.add(optimizer.learningRates()[0]);

            assertTrue(seen.get(1) < seen.get(0), seen.toString());
            assertEquals(seen.get(1), seen.get(2), "a skipped step changes nothing");
            assertTrue(seen.get(3) < seen.get(2), seen.toString());

            // The scheduler moved three times for four batches.
            var reference = new Vector(Tensor.ones(4));
            try (var other = Optimizer.sgd(reference, 0.1).build()) {
                var scheduler = LRScheduler.warmupCosine(other, 4, 8, 0.0);
                for (int i = 0; i < 3; i++) scheduler.step();
                assertEquals(other.learningRates()[0], rates.getFirst(), 1E-12);
            }
        }
    }
}
