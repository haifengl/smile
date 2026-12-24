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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.vision.yolo.result.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the official nano models and compares with outputs recorded from the
 * reference implementation. Needs {@code SMILE_YOLO_DIR} with {@code models/}
 * and {@code reference/}; skipped otherwise.
 */
@Tag("integration")
public class OnnxReferenceTest {
    private static Path dir() {
        String dir = System.getenv("SMILE_YOLO_DIR");
        Assumptions.assumeTrue(dir != null && Files.isDirectory(Path.of(dir, "models")), "SMILE_YOLO_DIR is not set");
        return Path.of(dir);
    }

    private static Path model(String suffix) {
        return dir().resolve("models/yolo26n" + suffix + ".onnx");
    }

    private static BufferedImage image(String name) throws IOException {
        return ImageIO.read(dir().resolve("reference/" + name + ".png").toFile());
    }

    private static List<float[]> reference(String task, String image, String kind) throws IOException {
        var rows = new ArrayList<float[]>();
        for (String line : Files.readAllLines(dir().resolve("reference/" + task + ".txt"))) {
            String[] f = line.split(" ");
            if (f[0].equals(image) && f[1].equals(kind)) {
                float[] row = new float[f.length - 2];
                for (int i = 0; i < row.length; i++) row[i] = Float.parseFloat(f[i + 2]);
                rows.add(row);
            }
        }
        return rows;
    }

    /** Finds the reference row {x1, y1, x2, y2, score, class} of a box. */
    private static int match(List<float[]> expected, BoundingBox box, int classId) {
        int best = -1;
        double iou = 0;
        for (int i = 0; i < expected.size(); i++) {
            float[] e = expected.get(i);
            double v = box.iou(new BoundingBox(e[0], e[1], e[2], e[3]));
            if ((int) e[5] == classId && v > iou) {
                best = i;
                iou = v;
            }
        }
        assertTrue(iou > 0.95, "No reference box for " + box + " of class " + classId + ", best IoU " + iou);
        return best;
    }

    @Test
    public void testDetect() throws IOException {
        try (var model = YoloModels.detect(model(""))) {
            var images = List.of(image("bus"), image("zidane"));
            var results = model.predict(images);
            String[] names = {"bus", "zidane"};
            for (int i = 0; i < names.length; i++) {
                var expected = reference("detect", names[i], "box");
                var detections = results.get(i).detections();
                assertEquals(expected.size(), detections.size(), names[i]);
                for (var d : detections) {
                    float[] e = expected.get(match(expected, d.box(), d.classId()));
                    assertEquals(e[4], d.confidence(), 0.02, d.label());
                }
            }
            assertEquals("bus", results.getFirst().detections().getFirst().label());
        }
    }

    @Test
    public void testSegment() throws IOException {
        try (var model = YoloModels.segment(model("-seg"))) {
            for (String name : List.of("bus", "zidane")) {
                var expected = reference("segment", name, "box");
                var result = model.predict(image(name));
                assertEquals(expected.size(), result.segmentations().size(), name);
                for (var s : result.segmentations()) {
                    int i = match(expected, s.box(), s.classId());
                    var truth = ImageIO.read(dir().resolve("reference/segment-" + name + "-mask" + i + ".png").toFile()).getRaster();
                    boolean[] mask = s.mask().toFullMask();
                    int both = 0, either = 0;
                    for (int y = 0; y < result.imageHeight(); y++) {
                        for (int x = 0; x < result.imageWidth(); x++) {
                            boolean a = mask[y * result.imageWidth() + x], b = truth.getSample(x, y, 0) > 0;
                            if (a && b) both++;
                            if (a || b) either++;
                        }
                    }
                    assertTrue(both > 0.95 * either, name + " mask " + i + " IoU " + (double) both / either);
                }
            }
        }
    }

    @Test
    public void testClassify() throws IOException {
        try (var model = YoloModels.classify(model("-cls"))) {
            for (String name : List.of("bus", "zidane")) {
                var expected = reference("classify", name, "top");
                var top = model.predict(image(name)).topK();
                for (int i = 0; i < 3; i++) {
                    assertEquals((int) expected.get(i)[0], top.get(i).classId(), name);
                    assertEquals(expected.get(i)[1], top.get(i).probability(), 0.02, name);
                }
            }
        }
    }

    @Test
    public void testPose() throws IOException {
        try (var model = YoloModels.pose(model("-pose"))) {
            for (String name : List.of("bus", "zidane")) {
                var expected = reference("pose", name, "box");
                var keypoints = reference("pose", name, "kpt");
                var poses = model.predict(image(name)).poses();
                assertEquals(expected.size(), poses.size(), name);
                for (var p : poses) {
                    float[] truth = keypoints.get(match(expected, p.box(), p.classId()));
                    for (int k = 0; k < p.keypoints().size(); k++) {
                        var point = p.keypoints().get(k);
                        assertEquals(truth[3 * k + 2], point.confidence(), 0.05, name + " visibility " + k);
                        if (truth[3 * k + 2] > 0.5) {
                            assertEquals(truth[3 * k], point.x(), 4, name + " x " + k);
                            assertEquals(truth[3 * k + 1], point.y(), 4, name + " y " + k);
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testOrientedBoxes() throws IOException {
        try (var model = YoloModels.obb(model("-obb"))) {
            var result = model.predict(image("boats"));
            // {cx, cy, w, h, angle, score, class}
            var expected = reference("obb", "boats", "obb");
            int matched = 0;
            for (var d : result.detections()) {
                for (float[] e : expected) {
                    var box = new OrientedBox(e[0], e[1], e[2], e[3], e[4]);
                    if ((int) e[6] == d.classId() && smile.vision.yolo.postprocess.RotatedIou.of(box, d.box()) > 0.9) {
                        matched++;
                        break;
                    }
                }
            }
            assertTrue(matched >= 0.95 * expected.size(), matched + " of " + expected.size() + " matched");
            assertEquals(expected.size(), result.detections().size(), 0.05 * expected.size());
        }
    }

    @Test
    public void testSemantic() throws IOException {
        try (var model = YoloModels.semantic(model("-sem"))) {
            for (String name : List.of("bus", "zidane")) {
                var result = model.predict(image(name));
                var truth = ImageIO.read(dir().resolve("reference/semantic-" + name + ".png").toFile()).getRaster();
                int same = 0;
                for (int y = 0; y < result.imageHeight(); y++) {
                    for (int x = 0; x < result.imageWidth(); x++) {
                        if (result.classAt(x, y) == truth.getSample(x, y, 0)) same++;
                    }
                }
                double agreement = (double) same / result.classMap().length;
                assertTrue(agreement > 0.98, name + " pixel agreement " + agreement);
            }
        }
    }

    @Test
    public void testDepth() throws IOException {
        try (var model = YoloModels.depth(model("-depth"))) {
            for (String name : List.of("bus", "zidane")) {
                var result = model.predict(image(name));
                var truth = ByteBuffer.wrap(Files.readAllBytes(dir().resolve("reference/depth-" + name + ".f32")))
                        .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                double error = 0;
                for (int i = 0; i < result.depthMap().length; i++) {
                    error += Math.abs(result.depthMap()[i] - truth.get(i)) / truth.get(i);
                }
                error /= result.depthMap().length;
                assertTrue(error < 0.02, name + " mean relative error " + error);
            }
        }
    }
}
