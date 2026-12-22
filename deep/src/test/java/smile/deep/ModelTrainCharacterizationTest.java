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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.optim.lr.ReduceLROnPlateau;
import smile.deep.optim.lr.StepLR;
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.metric.Accuracy;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pins the observable behaviour of {@link Model#train}, a shorthand over {@code Trainer}: the loss
 * trajectory, when the learning rate schedule is consulted, the log lines and their cadence, train/eval mode, and the
 * checkpoint files. The expected values come from a plain Java implementation of the same logistic regression.
 *
 * @author Haifeng Li
 */
public class ModelTrainCharacterizationTest {
    private static final float[][] X = {{1f, 0f}, {0f, 1f}, {1f, 1f}, {-1f, -0.5f}};
    private static final long[] Y = {0, 1, 1, 0};
    /** Not a multiple of 100, so that the running loss crosses the epoch boundary. */
    private static final int BATCHES = 1050;
    private static final int EPOCHS = 2;
    private static final double INITIAL_RATE = 0.05;

    private static double rate(int step) {
        return 0.02 / (1 + 0.001 * step);
    }

    /** One sample per batch, in a fixed order. */
    private static Dataset dataset(int batches) {
        return new Dataset() {
            @Override public long size() { return batches; }
            @Override public void close() { }
            @Override public Iterator<SampleBatch> iterator() {
                return new Iterator<>() {
                    int i = 0;
                    @Override public boolean hasNext() { return i < batches; }
                    @Override public SampleBatch next() {
                        int k = i++ % X.length;
                        return new SampleBatch(Tensor.of(X[k].clone(), 1, 2), Tensor.of(new long[]{Y[k]}, 1));
                    }
                };
            }
        };
    }

    /** The reference: logits = Wx + b, loss = -log softmax(logits)[y], plain SGD. */
    private static final class Reference {
        final double[][] w = {{0.1, -0.2}, {-0.3, 0.4}};
        final double[] b = {0.05, -0.05};

        double[] logits(float[] x) {
            return new double[]{w[0][0] * x[0] + w[0][1] * x[1] + b[0], w[1][0] * x[0] + w[1][1] * x[1] + b[1]};
        }

        double step(float[] x, int y, double lr) {
            double[] z = logits(x);
            double p0 = 1 / (1 + Math.exp(z[1] - z[0]));
            double[] p = {p0, 1 - p0};
            for (int c = 0; c < 2; c++) {
                double g = p[c] - (c == y ? 1 : 0);
                w[c][0] -= lr * g * x[0];
                w[c][1] -= lr * g * x[1];
                b[c] -= lr * g;
            }
            return -Math.log(p[y]);
        }

        /** The mean loss over the samples. */
        double loss() {
            double sum = 0;
            for (int i = 0; i < X.length; i++) {
                double[] z = logits(X[i]);
                int y = (int) Y[i];
                sum += Math.log1p(Math.exp(z[1 - y] - z[y]));
            }
            return sum / X.length;
        }

        double accuracy() {
            int correct = 0;
            for (int i = 0; i < X.length; i++) {
                double[] z = logits(X[i]);
                if ((z[1] > z[0] ? 1 : 0) == Y[i]) correct++;
            }
            return (double) correct / X.length;
        }

        double[] parameters() {
            return new double[]{w[0][0], w[0][1], w[1][0], w[1][1], b[0], b[1]};
        }
    }

    private static SequentialBlock net() {
        return new SequentialBlock(Layer.logSoftmax(2, 2));
    }

    /** Weight matrix followed by bias. */
    private static double[] parameters(SequentialBlock net) {
        List<Double> values = new ArrayList<>();
        Map<String, Tensor> weights = net.weights();
        weights.values().stream()
                .sorted((s, t) -> Integer.compare(t.dim(), s.dim()))
                .forEach(t -> { for (float v : t.floatArray()) values.add((double) v); });
        weights.values().forEach(Tensor::close);
        return values.stream().mapToDouble(Double::doubleValue).toArray();
    }

    private static void initialize(SequentialBlock net) {
        Map<String, Tensor> weights = net.weights();
        Map<String, Tensor> init = new java.util.LinkedHashMap<>();
        weights.forEach((name, t) -> {
            init.put(name, t.dim() == 2
                    ? Tensor.of(new float[]{0.1f, -0.2f, -0.3f, 0.4f}, 2, 2)
                    : Tensor.of(new float[]{0.05f, -0.05f}, 2));
            t.close();
        });
        net.loadWeights(init, true);
        init.values().forEach(Tensor::close);
    }

    @Test
    void testGivenFixedDataThenTrainingFollowsTheReference(@TempDir Path dir) throws Exception {
        SequentialBlock block = net();
        initialize(block);
        Model model = new Model(block);
        Optimizer optimizer = Optimizer.sgd(model.net(), INITIAL_RATE).build();

        List<Integer> scheduleCalls = new ArrayList<>();
        model.setScheduler(LRScheduler.schedule(optimizer, t -> {
            scheduleCalls.add(t);
            return rate(t);
        }));

        List<Double> losses = new ArrayList<>();
        Loss nll = Loss.nll();
        int[] validationCalls = {0};
        Loss recording = (input, target) -> {
            Tensor error = nll.apply(input, target);
            if (model.isTraining()) {
                losses.add((double) error.floatValue());
            } else {
                validationCalls[0]++;   // the validation loss
            }
            return error;
        };

        PrintStream stderr = System.err;
        var captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try (var train = dataset(BATCHES); var test = dataset(X.length)) {
            model.eval();   // train() must switch the mode itself
            model.train(EPOCHS, optimizer, recording, train, test, dir.resolve("ck").toString(), new Accuracy());
        } finally {
            System.setErr(stderr);
        }

        // Replay with the reference.
        var reference = new Reference();
        List<String> expectedLines = new ArrayList<>();
        List<Double> expectedLineLosses = new ArrayList<>();
        List<Integer> expectedCalls = new ArrayList<>();
        double lr = INITIAL_RATE, running = 0;
        double[] afterFirstEpoch = null;
        int step = 0;
        for (int epoch = 1; epoch <= EPOCHS; epoch++) {
            for (int i = 0; i < BATCHES; i++) {
                int k = i % X.length;
                double loss = reference.step(X[k], (int) Y[k], lr);
                assertEquals(loss, losses.get(step), 1E-3, "loss of batch " + (step + 1));
                running += loss;
                lr = rate(++step);
                expectedCalls.add(step);
                if (step % 100 == 0) {
                    String line = String.format("Epoch: %d | Step: %d | Loss: # | LR: %.5f", epoch, step, lr);
                    expectedLines.add(line);
                    expectedLineLosses.add(running / 100);
                    running = 0;
                }
            }
            expectedLines.add(String.format("Epoch: %d | Step: %d | Accuracy: %.4f | loss: #", epoch, step, reference.accuracy()));
            expectedLineLosses.add(reference.loss());
            if (epoch == 1) afterFirstEpoch = reference.parameters();
        }

        assertEquals(EPOCHS * BATCHES, losses.size(), "training batches run in training mode");
        assertEquals(EPOCHS * X.length, validationCalls[0]);
        assertEquals(expectedCalls, scheduleCalls);
        assertTrue(model.isTraining(), "the model is left in training mode");

        Pattern lossField = Pattern.compile("([Ll]oss): (\\d+[.,]\\d{4})");
        List<String> lines = captured.toString(StandardCharsets.UTF_8).lines()
                .filter(l -> l.contains("smile.deep.train.ProgressLogger - "))
                .map(l -> l.substring(l.indexOf("Epoch:")))
                .toList();
        List<Double> lineLosses = new ArrayList<>();
        List<String> masked = lines.stream().map(l -> {
            var m = lossField.matcher(l);
            if (!m.find()) return l;
            lineLosses.add(Double.parseDouble(m.group(2).replace(',', '.')));
            return m.replaceFirst("$1: #");
        }).toList();
        assertEquals(expectedLines, masked);
        for (int i = 0; i < lineLosses.size(); i++) {
            assertEquals(expectedLineLosses.get(i), lineLosses.get(i), 2E-4, lines.get(i));
        }

        String[] checkpoints = dir.toFile().list();
        assertNotNull(checkpoints);
        Arrays.sort(checkpoints);
        assertArrayEquals(new String[]{"ck-1.safetensors", "ck-2.safetensors"}, checkpoints);
        assertArrayEquals(reference.parameters(), parameters(block), 1E-3);
        for (int epoch = 1; epoch <= EPOCHS; epoch++) {
            SequentialBlock saved = net();
            saved.load(dir.resolve("ck-" + epoch + ".safetensors").toString());
            assertArrayEquals(epoch == 1 ? afterFirstEpoch : reference.parameters(), parameters(saved), 1E-3,
                    "checkpoint of epoch " + epoch);
        }
    }

    @Test
    void testGivenLbfgsAndAnEpochSchedulerThenTrainStepsBoth() throws Exception {
        var block = net();
        initialize(block);
        var model = new Model(block);
        var optimizer = Optimizer.lbfgs(model.net(), 0.5).option("max_iter", 3).build();
        var scheduler = new StepLR(optimizer, 1, 0.5);
        model.setScheduler(scheduler);
        double[] before = parameters(block);
        try (var train = dataset(X.length)) {
            model.train(2, optimizer, Loss.nll(), train);
        }
        assertArrayEquals(new double[]{0.125}, optimizer.learningRates(), 1E-12);
        assertFalse(Arrays.equals(before, parameters(block)));

        assertThrows(IllegalArgumentException.class,
                () -> model.setScheduler(ReduceLROnPlateau.builder(optimizer).build()));
        var other = Optimizer.sgd(model.net(), 0.1).build();
        try (var train = dataset(X.length)) {
            assertThrows(IllegalArgumentException.class, () -> model.train(1, other, Loss.nll(), train));
        }
    }
}

