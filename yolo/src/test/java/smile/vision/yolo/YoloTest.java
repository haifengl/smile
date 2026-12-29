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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.backend.RawTensor;
import smile.vision.yolo.postprocess.*;
import smile.vision.yolo.preprocess.*;
import smile.vision.yolo.result.*;
import static org.junit.jupiter.api.Assertions.*;

/** Preprocessing and decoding on synthetic inputs. Needs no native library. */
public class YoloTest {
    private static final InferenceTiming TIMING = new InferenceTiming(0, 0, 0);

    private static YoloMetadata metadata(YoloTask task, boolean end2end) {
        return metadata(task, Map.of("end2end", end2end ? "True" : "False"));
    }

    private static YoloMetadata metadata(YoloTask task, Map<String, String> extra) {
        var map = new java.util.HashMap<>(extra);
        map.put("task", task.name().toLowerCase());
        map.put("names", "{0: 'cat', 1: \"cat's toy\"}");
        map.put("imgsz", "[64, 64]");
        if (task == YoloTask.POSE) map.put("kpt_shape", "[2, 3]");
        return YoloMetadata.parse(java.util.Collections.unmodifiableMap(map), YoloConfig.defaults(), null);
    }

    private static RawOutputs outputs(long[] shape, float... data) {
        return new RawOutputs(List.of(new RawTensor("output0", shape, data)));
    }

    @Test
    public void testThatMetadataIsParsed() {
        var m = metadata(YoloTask.POSE, true);
        assertEquals(YoloTask.POSE, m.task());
        assertEquals(64, m.inputHeight());
        assertEquals("cat's toy", m.label(1));
        assertEquals("7", m.label(7));
        assertTrue(m.end2end());
        assertEquals(2, m.numKeypoints());
        assertEquals(3, m.keypointDims());
    }

    @Test
    public void testThatAMissingTaskIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> YoloMetadata.parse(Map.of(), YoloConfig.defaults(), null));
    }

    @Test
    public void testThatTheExportLayoutFollowsTheNmsArg() {
        // The end2end flag alone is ambiguous: an nms=True export writes end2end=false but emits rows.
        assertTrue(metadata(YoloTask.DETECT, Map.of("end2end", "False", "args", "{'batch': 1, 'nms': True}")).end2end());
        assertFalse(metadata(YoloTask.DETECT, Map.of("end2end", "True", "args", "{'nms': None}")).end2end());
        // nms=False and no flag: the common exports.
        assertTrue(metadata(YoloTask.DETECT, Map.of("end2end", "True", "args", "{'nms': False}")).end2end());
        assertTrue(metadata(YoloTask.DETECT, Map.of("end2end", "True")).end2end());
        // A format that ignores nms=False and keeps the raw anchors.
        assertFalse(metadata(YoloTask.DETECT, Map.of("end2end", "False", "args", "{'nms': False}")).end2end());
        // Dense tasks have no box rows at all.
        assertFalse(metadata(YoloTask.DEPTH, Map.of("args", "{'nms': False}")).end2end());
        assertFalse(metadata(YoloTask.DEPTH, Map.of()).end2end());
    }

    @Test
    public void testThatLetterboxKeepsTheAspectRatioAndPads() {
        var image = new BufferedImage(20, 10, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 10; y++) for (int x = 0; x < 20; x++) image.setRGB(x, y, 0xff0000);
        var batch = YoloPreprocessor.letterbox(List.of(image), 40, 40);
        var t = batch.transforms().getFirst();
        assertEquals(2.0, t.scaleX());
        assertEquals(10, t.padTop());
        assertEquals(0, t.padLeft());
        assertEquals(114 / 255f, batch.data()[0], 1e-6);                 // red padding
        assertEquals(1f, batch.data()[20 * 40 + 5], 1e-6);               // red image
        assertEquals(0f, batch.data()[40 * 40 + 20 * 40 + 5], 1e-6);     // green image
        assertEquals(5f, t.toImageY(20), 1e-6);
        assertEquals(10f, t.toImageY(1000), 1e-6);
    }

    @Test
    public void testThatGrayImagesAreNotBrightened() {
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_BYTE_GRAY);
        image.getRaster().setSample(0, 0, 0, 128);
        var batch = YoloPreprocessor.stretch(List.of(image), 4, 4);
        assertEquals(128 / 255f, batch.data()[0], 1e-6);
        assertEquals(128 / 255f, batch.data()[16], 1e-6);
    }

    @Test
    public void testThatBilinearResizeAlignsPixelCenters() {
        float[] up = Resampler.bilinear(new float[] {0, 10}, 2, 1, 4, 1, false);
        assertArrayEquals(new float[] {0, 2.5f, 7.5f, 10}, up, 1e-5f);
        float[] down = Resampler.bilinear(new float[] {0, 4, 8, 12}, 4, 1, 2, 1, true);
        assertTrue(down[0] > 2 && down[1] < 10, "antialiasing averages the covered pixels");
    }

    @Test
    public void testThatEndToEndDetectionsAreFilteredAndUnscaled() {
        var t = LetterboxTransform.of(128, 64, 64, 64);
        var out = outputs(new long[] {1, 2, 6},
                8, 20, 40, 40, 0.9f, 1,
                0, 0, 5, 5, 0.1f, 0);
        var result = new DetectPostprocessor(metadata(YoloTask.DETECT, true), YoloConfig.defaults())
                .decode(out, 0, t, TIMING);
        assertEquals(1, result.detections().size());
        assertEquals(new BoundingBox(16, 8, 80, 48), result.detections().getFirst().box());
        assertEquals("cat's toy", result.detections().getFirst().label());
    }

    @Test
    public void testThatOtherDetectionsAreSuppressed() {
        // {cx, cy, w, h} and two class scores of three anchors, column by column.
        var out = outputs(new long[] {1, 6, 3},
                20, 21, 50,
                20, 20, 50,
                10, 10, 10,
                10, 10, 10,
                0.8f, 0.7f, 0.1f,
                0.1f, 0.1f, 0.6f);
        var result = new DetectPostprocessor(metadata(YoloTask.DETECT, false), YoloConfig.defaults())
                .decode(out, 0, LetterboxTransform.of(64, 64, 64, 64), TIMING);
        assertEquals(2, result.detections().size());
        assertEquals(new BoundingBox(15, 15, 25, 25), result.detections().get(0).box());
        assertEquals(1, result.detections().get(1).classId());
    }

    @Test
    public void testThatEmbeddedNmsRowsAreDecoded() {
        // An nms=True export writes end2end=false, yet its output is (1, 1000, 6) rows like nms=False.
        var out = outputs(new long[] {1, 2, 6},
                8, 20, 40, 40, 0.9f, 1,
                0, 0, 5, 5, 0.1f, 0);
        var result = new DetectPostprocessor(
                metadata(YoloTask.DETECT, Map.of("end2end", "False", "args", "{'nms': True}")), YoloConfig.defaults())
                .decode(out, 0, LetterboxTransform.of(128, 64, 64, 64), TIMING);
        assertEquals(1, result.detections().size());
        assertEquals(new BoundingBox(16, 8, 80, 48), result.detections().getFirst().box());
    }

    @Test
    public void testThatKeypointsAreDecoded() {
        var out = outputs(new long[] {1, 1, 12}, 0, 0, 32, 32, 0.9f, 0, 10, 12, 0.5f, 20, 22, 0.25f);
        var pose = new PosePostprocessor(metadata(YoloTask.POSE, true), YoloConfig.defaults())
                .decode(out, 0, LetterboxTransform.of(128, 128, 64, 64), TIMING).poses().getFirst();
        assertEquals(new Keypoint(20, 24, 0.5f), pose.keypoints().get(0));
        assertEquals(new Keypoint(40, 44, 0.25f), pose.keypoints().get(1));
    }

    @Test
    public void testThatMasksAreCroppedToTheirBox() {
        var mask = new InstanceMask(4, 4, new float[] {9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9, 9},
                LetterboxTransform.of(8, 8, 16, 16), new BoundingBox(2, 2, 6, 5), 0.5f);
        boolean[] full = mask.toFullMask();
        int count = 0;
        for (boolean b : full) if (b) count++;
        assertEquals(4 * 3, count);
        assertTrue(full[2 * 8 + 2]);
        assertFalse(full[0]);
    }

    @Test
    public void testThatLogitsBecomeProbabilitiesOnce() {
        var processor = new ClassifyPostprocessor(metadata(YoloTask.CLASSIFY, false), YoloConfig.defaults());
        var t = LetterboxTransform.of(64, 64, 64, 64);
        var fromLogits = processor.decode(outputs(new long[] {1, 2}, -1, 1), 0, t, TIMING);
        var fromProbabilities = processor.decode(outputs(new long[] {1, 2}, 0.25f, 0.75f), 0, t, TIMING);
        assertEquals(1, fromLogits.topK().getFirst().classId());
        assertEquals(1 / (1 + Math.exp(-2)), fromLogits.topK().getFirst().probability(), 1e-6);
        assertEquals(0.75, fromProbabilities.topK().getFirst().probability(), 1e-6);
    }

    @Test
    public void testThatRotatedOverlapIsExact() {
        var a = new OrientedBox(0, 0, 4, 2, 0);
        assertEquals(1, RotatedIou.of(a, a), 1e-9);
        assertEquals(1, RotatedIou.of(a, new OrientedBox(0, 0, 2, 4, (float) (Math.PI / 2))), 1e-5);
        assertEquals(1.0 / 3, RotatedIou.of(a, new OrientedBox(2, 0, 4, 2, 0)), 1e-6);
        assertEquals(0, RotatedIou.of(a, new OrientedBox(9, 0, 4, 2, 1)), 1e-9);
    }
}
