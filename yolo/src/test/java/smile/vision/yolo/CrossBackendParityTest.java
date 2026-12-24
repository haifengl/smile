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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.vision.yolo.backend.OnnxYoloBackend;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.backend.RawTensor;
import smile.vision.yolo.backend.TorchYoloBackend;
import smile.vision.yolo.preprocess.PreprocessedBatch;
import smile.vision.yolo.preprocess.YoloPreprocessor;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the same weights through ONNX Runtime and LibTorch on the same input and
 * compares the outputs. Needs {@code SMILE_YOLO_DIR} with the official nano
 * models as {@code .onnx} and converted {@code .safetensors}; skipped otherwise.
 * A GPU computes convolutions in reduced precision (TF32 on Ampere), so CUDA
 * results are held to wider tolerances.
 */
@Tag("integration")
public class CrossBackendParityTest {
    private static void check(String suffix, String image, Device device) throws IOException {
        String dir = System.getenv("SMILE_YOLO_DIR");
        Assumptions.assumeTrue(dir != null && Files.isDirectory(Path.of(dir, "models")), "SMILE_YOLO_DIR is not set");
        Path root = Path.of(dir);
        var config = YoloConfig.builder().device(device).build();
        try (var onnx = new OnnxYoloBackend(root.resolve("models/yolo26" + suffix + ".onnx"), config);
             var torch = new TorchYoloBackend(root.resolve("models/yolo26" + suffix + ".safetensors"), config)) {
            var metadata = onnx.metadata();
            assertEquals(metadata.task(), torch.metadata().task());
            // ImageNet names are spelled differently by different releases of the exporter.
            if (metadata.task() == YoloTask.CLASSIFY) assertEquals(metadata.names().size(), torch.metadata().names().size());
            else assertEquals(metadata.names(), torch.metadata().names());
            var images = List.of(ImageIO.read(root.resolve("reference/" + image + ".png").toFile()));
            int h = metadata.inputHeight(), w = metadata.inputWidth();
            PreprocessedBatch batch = switch (metadata.task()) {
                case CLASSIFY -> YoloPreprocessor.centerCrop(images, h, w);
                case DEPTH -> YoloPreprocessor.stretch(images, h, w);
                default -> YoloPreprocessor.letterbox(images, h, w);
            };
            RawOutputs expected = onnx.infer(batch);
            RawOutputs actual = torch.infer(batch);
            assertEquals(expected.tensors().size(), actual.tensors().size());
            switch (metadata.task()) {
                case DETECT, SEGMENT, POSE, OBB -> boxes(suffix, expected.get(0), actual.get(0), device.isCUDA());
                case CLASSIFY -> close(expected.get(0), actual.get(0), device.isCUDA() ? 1e-2 : 1e-4);
                case SEMANTIC -> {
                    int same = 0;
                    float[] a = expected.get(0).data(), b = actual.get(0).data();
                    assertEquals(a.length, b.length);
                    for (int i = 0; i < a.length; i++) if (a[i] == b[i]) same++;
                    assertTrue(same > 0.999 * a.length, "pixel agreement " + (double) same / a.length);
                }
                case DEPTH -> {
                    float[] a = expected.get(0).data(), b = actual.get(0).data();
                    assertEquals(a.length, b.length);
                    double error = 0;
                    for (int i = 0; i < a.length; i++) error += Math.abs(a[i] - b[i]) / a[i];
                    assertTrue(error / a.length < 1e-3, "mean relative error " + error / a.length);
                }
            }
            if (metadata.task() == YoloTask.SEGMENT) close(expected.get(1), actual.get(1), device.isCUDA() ? 5e-2 : 1e-2);
        }
    }

    private static void close(RawTensor expected, RawTensor actual, double tolerance) {
        assertArrayEquals(expected.shape(), actual.shape());
        assertArrayEquals(expected.data(), actual.data(), (float) tolerance);
    }

    /** Matches every confident row with a row of the same class; equal scores may be ordered differently. */
    private static void boxes(String model, RawTensor expected, RawTensor actual, boolean gpu) {
        assertArrayEquals(expected.shape(), actual.shape());
        int width = (int) expected.shape()[2], rows = (int) expected.shape()[1];
        float[] a = expected.data(), b = actual.data();
        int checked = 0;
        for (int i = 0; i < rows; i++) {
            if (a[i * width + 4] < 0.26) continue;
            double best = Double.MAX_VALUE;
            String closest = "no row of the class";
            for (int j = 0; j < rows; j++) {
                if (a[i * width + 5] != b[j * width + 5]) continue;
                double worst = 0;
                for (int k = 0; k < width; k++) {
                    double tolerance = k == 4 ? (gpu ? 2e-2 : 1e-3) : (gpu ? 0.5 : 0.1);
                    worst = Math.max(worst, Math.abs(a[i * width + k] - b[j * width + k]) / tolerance);
                }
                if (worst < best) {
                    best = worst;
                    closest = java.util.Arrays.toString(java.util.Arrays.copyOfRange(b, j * width, j * width + Math.min(width, 9)));
                }
            }
            assertTrue(best <= 1, model + " row " + i + ": " + java.util.Arrays.toString(
                    java.util.Arrays.copyOfRange(a, i * width, i * width + Math.min(width, 9))) + " but " + closest);
            checked++;
        }
        assertTrue(checked > 0);
    }

    @Test
    public void testDetect() throws IOException {
        check("n", "bus", Device.CPU());
    }

    @Test
    public void testDetectSmall() throws IOException {
        check("s", "zidane", Device.CPU());
    }

    @Test
    public void testSegment() throws IOException {
        check("n-seg", "bus", Device.CPU());
    }

    @Test
    public void testClassify() throws IOException {
        check("n-cls", "bus", Device.CPU());
    }

    @Test
    public void testPose() throws IOException {
        check("n-pose", "bus", Device.CPU());
    }

    @Test
    public void testOrientedBoxes() throws IOException {
        check("n-obb", "boats", Device.CPU());
    }

    @Test
    public void testSemantic() throws IOException {
        check("n-sem", "bus", Device.CPU());
    }

    @Test
    public void testDepth() throws IOException {
        check("n-depth", "bus", Device.CPU());
    }

    @Test
    @Tag("cuda")
    public void testAllTasksOnCuda() throws IOException {
        Assumptions.assumeTrue(smile.deep.CUDA.isAvailable(), "No CUDA device");
        check("n", "bus", Device.CUDA());
        check("n-seg", "bus", Device.CUDA());
        check("n-cls", "bus", Device.CUDA());
        check("n-pose", "bus", Device.CUDA());
        check("n-obb", "boats", Device.CUDA());
        check("n-sem", "bus", Device.CUDA());
        check("n-depth", "bus", Device.CUDA());
    }
}
