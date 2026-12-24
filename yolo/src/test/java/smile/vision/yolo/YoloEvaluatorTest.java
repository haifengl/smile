/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE YOLO is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE YOLO is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE YOLO. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.vision.yolo;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import smile.vision.yolo.eval.*;
import smile.vision.yolo.result.*;
import static org.junit.jupiter.api.Assertions.*;

/** The evaluators against pycocotools and hand calculations, and the visualizer. Needs no native library. */
public class YoloEvaluatorTest {
    private static final InferenceTiming TIMING = new InferenceTiming(0, 0, 0);
    private int seed = 7;

    /** The generator that produced the same data for pycocotools. */
    private int random(int n) {
        seed = (int) ((seed * 1103515245L + 12345) % 2147483648L);
        return (seed >> 8) % n;
    }

    private int jitter(int s) {
        return random(2 * s + 1) - s;
    }

    private Detection detection(int x, int y, int w, int h, int classId) {
        float score = (1 + random(100000)) / 100001f;
        return new Detection(new BoundingBox(x, y, x + w, y + h), classId, "", score);
    }

    @Test
    public void testThatAveragePrecisionMatchesPycocotools() {
        var evaluator = new DetectionEvaluator();
        for (int image = 0; image < 30; image++) {
            var truth = new ArrayList<GroundTruth.Box>();
            var found = new ArrayList<Detection>();
            int objects = 1 + random(6);
            for (int g = 0; g < objects; g++) {
                int x = random(500), y = random(500), w = 20 + random(120), h = 20 + random(120), c = random(3);
                truth.add(new GroundTruth.Box(new BoundingBox(x, y, x + w, y + h), c));
                if (random(10) < 8) {
                    int dx = jitter(w / 6), dy = jitter(h / 6), dw = jitter(w / 8), dh = jitter(h / 8);
                    found.add(detection(x + dx, y + dy, w + dw, h + dh, c));
                }
            }
            int spurious = random(4);
            for (int f = 0; f < spurious; f++) {
                int c = random(3), x = random(500), y = random(500), w = 20 + random(120), h = 20 + random(120);
                found.add(detection(x, y, w, h, c));
            }
            evaluator.add(new DetectionResult(640, 640, found, TIMING), truth);
        }
        var metrics = evaluator.compute();
        assertEquals(0.2093109164263445, metrics.map5095(), 1e-9);
        assertEquals(0.5793446693471216, metrics.map50(), 1e-9);
        assertEquals(0.08239787689476845, metrics.map75(), 1e-9);
    }

    @Test
    public void testThatKeypointSimilarityDecidesPoseMatches() {
        var points = List.of(new Keypoint(10, 10, 1), new Keypoint(20, 20, 1));
        var box = new BoundingBox(0, 0, 100, 100);
        var truth = List.of(new GroundTruth.Pose(box, 0, points, 10000));
        var evaluator = new PoseEvaluator(new double[] {0.05, 0.05});
        evaluator.add(new PoseResult(100, 100, List.of(new Pose(box, 0, "", 0.9f, points)), TIMING), truth);
        assertEquals(1, evaluator.compute().map5095(), 1e-9);

        // Each point 10 pixels off: exp(-100 / (2 * 10000 * 0.01)) = 0.607, above 0.5, 0.55 and 0.6 only.
        evaluator.reset();
        var shifted = List.of(new Keypoint(20, 10, 1), new Keypoint(30, 20, 1));
        evaluator.add(new PoseResult(100, 100, List.of(new Pose(box, 0, "", 0.9f, shifted)), TIMING), truth);
        assertEquals(0.3, evaluator.compute().map5095(), 1e-9);
        assertEquals(1, evaluator.compute().map50(), 1e-9);
    }

    @Test
    public void testThatRotatedBoxesAreMatched() {
        var box = new OrientedBox(10, 10, 8, 2, 0.5f);
        var evaluator = new ObbEvaluator();
        evaluator.add(new ObbResult(40, 40, List.of(new ObbDetection(box, 0, "", 0.9f)), TIMING),
                List.of(new GroundTruth.Oriented(box, 0)));
        assertEquals(1, evaluator.compute().map5095(), 1e-9);
    }

    @Test
    public void testClassificationMetrics() {
        var evaluator = new ClassificationEvaluator();
        float[] p = {0.1f, 0.6f, 0.3f};
        var result = new ClassificationResult(1, 1, List.of(), p, TIMING);
        evaluator.add(result, 1);
        evaluator.add(result, 2);
        var metrics = evaluator.compute();
        assertEquals(0.5, metrics.top1());
        assertEquals(1, metrics.top5());
        assertEquals((2.0 / 3 + 0) / 2, metrics.macroF1(), 1e-9);
        assertEquals(1, metrics.confusion()[2][1]);
    }

    @Test
    public void testSemanticMetricsSkipIgnoredPixels() {
        var evaluator = new SemanticEvaluator(3, 255);
        evaluator.add(new SemanticResult(4, 1, new int[] {0, 0, 1, 1}, TIMING), new int[] {0, 1, 1, 255});
        var metrics = evaluator.compute();
        assertEquals(2.0 / 3, metrics.pixelAccuracy(), 1e-9);
        assertEquals(0.5, metrics.meanIoU(), 1e-9);
        assertEquals(0.5, metrics.frequencyWeightedIoU(), 1e-9);
        assertTrue(Double.isNaN(metrics.perClassIoU()[2]));
    }

    @Test
    public void testDepthMetricsWithAndWithoutScaling() {
        var result = new DepthResult(3, 1, new float[] {2, 4, 9}, 2, 9, DepthSpace.LINEAR, TIMING);
        var plain = new DepthEvaluator(false);
        plain.add(result, new float[] {1, 2, 0});
        assertEquals(1, plain.compute().absRel(), 1e-9);
        assertEquals(Math.sqrt(2.5), plain.compute().rmse(), 1e-9);
        assertEquals(0, plain.compute().delta3(), 1e-9);
        var scaled = new DepthEvaluator(true);
        scaled.add(result, new float[] {1, 2, 0});
        assertEquals(0, scaled.compute().absRel(), 1e-9);
        assertEquals(1, scaled.compute().delta1(), 1e-9);
    }

    /** Labels need fonts, which minimal container images lack. */
    private static boolean fontsAvailable() {
        var g = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics();
        try {
            g.getFontMetrics().stringWidth("a");
            return true;
        } catch (LinkageError | InternalError ex) {
            return false;
        } finally {
            g.dispose();
        }
    }

    @Test
    public void testThatEveryResultCanBeDrawn() {
        org.junit.jupiter.api.Assumptions.assumeTrue(fontsAvailable(), "No fonts");
        var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        var box = new BoundingBox(1, 1, 6, 6);
        List<YoloResult> results = List.of(
                new DetectionResult(8, 8, List.of(new Detection(box, 0, "a", 0.5f)), TIMING),
                new PoseResult(8, 8, List.of(new Pose(box, 0, "a", 0.5f, List.of(new Keypoint(2, 2, 1)))), TIMING),
                new ObbResult(8, 8, List.of(new ObbDetection(new OrientedBox(4, 4, 4, 2, 1), 0, "a", 0.5f)), TIMING),
                new ClassificationResult(8, 8, List.of(new Classification(0, "a", 1)), new float[] {1}, TIMING),
                new SemanticResult(8, 8, new int[64], TIMING),
                new DepthResult(8, 8, new float[64], 0, 0, DepthSpace.LINEAR, TIMING));
        for (var result : results) {
            var drawn = YoloVisualizer.draw(image, result);
            assertEquals(8, drawn.getWidth());
            assertNotSame(image, drawn);
        }
        assertEquals(0, image.getRGB(4, 4) & 0xffffff, "the input is not modified");
    }
}
