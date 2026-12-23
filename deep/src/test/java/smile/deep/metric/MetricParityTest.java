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
package smile.deep.metric;

import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import smile.deep.CUDA;
import smile.deep.tensor.Device;
import smile.deep.tensor.ParityFixtures;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The metrics against scikit-learn, computed in batches and merged from parts.
 *
 * @author Haifeng Li
 */
public class MetricParityTest {
    /** A metric and the inputs that it sees. */
    private record Case(Supplier<Metric> metric, Tensor output, Tensor target) {
    }

    private static double[] values(Tensor t) {
        return t.to(Device.CPU()).to(ScalarType.Double).contiguous().doubleArray();
    }

    /** Updates with the samples [start, end). */
    private static void update(Metric metric, Case c, long start, long end) {
        var scope = new AutoScope();
        Tensor.push(scope);
        try {
            metric.update(c.output.narrow(0, start, end - start), c.target.narrow(0, start, end - start));
        } finally {
            Tensor.pop();
        }
    }

    /** Returns the metric over the data in parts: of one instance, and merged from several. */
    private static Metric evaluate(Case c) {
        long n = c.output.size(0);
        long a = n / 3;
        long b = n / 2;
        Metric whole = c.metric.get();
        update(whole, c, 0, a);
        update(whole, c, a, b);
        update(whole, c, b, n);

        // merge(merge(a, b), c) and merge(a, merge(b, c)), and an empty part.
        Metric[] left = parts(c, a, b, n);
        left[0].merge(left[1]).merge(left[2]).merge(c.metric.get());
        Metric[] right = parts(c, a, b, n);
        right[1].merge(right[2]);
        Metric merged = c.metric.get().merge(right[0]).merge(right[1]);
        for (Metric other : List.of(left[0], merged)) {
            whole.results().forEach((name, value) ->
                    assertEquals(value, other.results().get(name), 1E-9, "merge of " + name));
        }
        return whole;
    }

    private static Metric[] parts(Case c, long a, long b, long n) {
        Metric[] parts = {c.metric.get(), c.metric.get(), c.metric.get()};
        update(parts[0], c, 0, a);
        update(parts[1], c, a, b);
        update(parts[2], c, b, n);
        return parts;
    }

    private static void verify(Device device) {
        try (var f = ParityFixtures.load("metrics")) {
            java.util.function.Function<String, Tensor> in = name -> f.get("in." + name).to(device);
            Tensor logits = in.apply("logits"), classes = in.apply("classes");

            var confusion = (ConfusionMatrix) evaluate(new Case(() -> new ConfusionMatrix(4), logits, classes));
            long[][] matrix = confusion.matrix();
            double[] golden = values(f.get("confusion"));
            for (int i = 0; i < 16; i++) assertEquals(golden[i], matrix[i / 4][i % 4], "cell " + i);
            check(f, "accuracy", confusion.compute());
            check(f, "top2", evaluate(new Case(() -> new TopKAccuracy(2), logits, classes)).compute());

            Tensor scores = in.apply("scores"), binary = in.apply("binary");
            check(f, "auroc", evaluate(new Case(AUROC::new, scores, binary)).compute());
            check(f, "ap", evaluate(new Case(AveragePrecision::new, scores, binary)).compute());
            var curve = (PrecisionRecallCurve) evaluate(new Case(PrecisionRecallCurve::new, scores, binary));
            var points = curve.points();
            assertArrayEquals(values(f.get("pr.precision")), points.precision(), 1E-12);
            assertArrayEquals(values(f.get("pr.recall")), points.recall(), 1E-12);
            assertArrayEquals(values(f.get("pr.thresholds")), points.thresholds(), 1E-12);

            Tensor probs = in.apply("probs");
            perClass(f, "auroc.classes", "AUROC", evaluate(new Case(AUROC::new, probs, classes)), 0, 1, 2, 3);
            perClass(f, "ap.classes", "AveragePrecision",
                    evaluate(new Case(AveragePrecision::new, probs, classes)), 0, 1, 2, 3);

            Tensor seg = in.apply("seg"), mask = in.apply("mask");
            Metric iou = evaluate3(new Case(() -> new IoU(4), seg, mask));
            check(f, "iou", iou.compute());
            perClass(f, "iou.classes", "IoU", iou, 0, 1, 3);
            assertTrue(Double.isNaN(iou.results().get("IoU[2]")), "a class that doesn't occur");
            Metric dice = evaluate3(new Case(() -> new Dice(4), seg, mask));
            check(f, "dice", dice.compute());
            perClass(f, "dice.classes", "Dice", dice, 0, 1, 3);

            Tensor output = in.apply("output"), target = in.apply("target");
            check(f, "mse", evaluate(new Case(MeanSquaredError::new, output, target)).compute());
            check(f, "mae", evaluate(new Case(MeanAbsoluteError::new, output, target)).compute());
            check(f, "r2", evaluate(new Case(R2Score::new, output, target)).compute());
            check(f, "perplexity", evaluate(new Case(Perplexity::new, logits, in.apply("tokens"))).compute());
        }
    }

    /** The segmentation data has 3 samples, which split into one each. */
    private static Metric evaluate3(Case c) {
        Metric whole = c.metric.get();
        update(whole, c, 0, 3);
        Metric merged = c.metric.get();
        for (int i = 0; i < 3; i++) {
            Metric part = c.metric.get();
            update(part, c, i, i + 1);
            merged.merge(part);
        }
        assertEquals(whole.compute(), merged.compute(), 1E-12);
        return whole;
    }

    private static void check(ParityFixtures f, String golden, double actual) {
        assertEquals(values(f.get(golden))[0], actual, 1E-9, golden);
    }

    private static void perClass(ParityFixtures f, String golden, String name, Metric metric, int... classes) {
        double[] expected = values(f.get(golden));
        for (int i = 0; i < classes.length; i++) {
            assertEquals(expected[i], metric.results().get(name + "[" + classes[i] + "]"), 1E-9,
                    golden + " " + classes[i]);
        }
    }

    @Test
    void metricsMatchScikitLearn() {
        verify(Device.CPU());
    }

    @Test
    void metricsMatchScikitLearnOnCuda() {
        assumeTrue(CUDA.isAvailable());
        verify(Device.CUDA());
    }

    @Test
    void existingMetricsMerge() {
        Tensor output = Tensor.of(new float[] {0.9f, 0.2f, 0.8f, 0.4f, 0.7f, 0.1f}, 6);
        Tensor target = Tensor.of(new long[] {1, 0, 0, 1, 1, 0}, 6);
        for (Supplier<Metric> metric : List.<Supplier<Metric>>of(Accuracy::new, Precision::new, Recall::new,
                F1Score::new)) {
            Case c = new Case(metric, output, target);
            evaluate(c);
        }
        assertThrows(IllegalArgumentException.class, () -> new Accuracy().merge(new Recall()));
    }

    @Test
    void emptyResetAndCollections() {
        var collection = new MetricCollection(new Accuracy(), new IoU(2), new AUROC(), new R2Score(),
                new MeanSquaredError(), new TopKAccuracy(1), new Perplexity());
        assertTrue(Double.isNaN(collection.results().get("IoU[1]")));
        assertTrue(Double.isNaN(collection.results().get("AUROC")));
        Tensor output = Tensor.of(new float[] {0.9f, 0.2f}, 2);
        Tensor target = Tensor.of(new long[] {1, 0}, 2);
        var iou = new IoU(2);
        iou.update(output, target);
        assertEquals(1.0, iou.compute(), 0);
        iou.reset();
        assertTrue(Double.isNaN(iou.compute()));
        assertThrows(IllegalArgumentException.class, () -> new MetricCollection(new Accuracy(), new Accuracy()));
        assertThrows(IllegalStateException.class, () -> {
            var curve = new PrecisionRecallCurve();
            curve.update(Tensor.of(new float[] {1, 2, 3}, 1, 3), Tensor.of(new long[] {0}, 1));
            curve.points();
        });
    }
}
