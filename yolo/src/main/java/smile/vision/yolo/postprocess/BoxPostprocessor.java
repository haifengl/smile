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
package smile.vision.yolo.postprocess;

import java.util.ArrayList;
import java.util.List;
import smile.vision.yolo.backend.RawOutputs;
import smile.vision.yolo.backend.RawTensor;
import smile.vision.yolo.result.BoundingBox;
import smile.vision.yolo.result.OrientedBox;
import smile.vision.yolo.YoloConfig;
import smile.vision.yolo.YoloMetadata;
import smile.vision.yolo.preprocess.LetterboxTransform;

/**
 * Reads the candidates of the box heads. An end-to-end head gives
 * {@code [batch, k, 6 + extra]} with non-overlapping rows; otherwise the head
 * gives {@code [batch, 4 + classes + extra, anchors]} with center-size boxes,
 * which need non-maximum suppression.
 */
abstract class BoxPostprocessor {
    final YoloMetadata metadata;
    final YoloConfig config;

    BoxPostprocessor(YoloMetadata metadata, YoloConfig config) {
        this.metadata = metadata;
        this.config = config;
    }

    /** Whether the boxes are rotated: then rows are {cx, cy, w, h, score, class, angle}. */
    boolean rotated() {
        return false;
    }

    /** Returns rows {box, score, class, extra...} in input coordinates by descending score. */
    final List<float[]> candidates(RawOutputs outputs, int index, int extra) {
        RawTensor t = outputs.get(0);
        if (t.shape().length != 3) {
            throw new IllegalArgumentException("Expected a 3-d detection output, not rank " + t.shape().length);
        }
        int offset = index * t.sizePerImage();
        float[] data = t.data();
        var rows = new ArrayList<float[]>();
        if (metadata.end2end()) {
            int count = (int) t.shape()[1], width = (int) t.shape()[2];
            if (width != 6 + extra) {
                throw new IllegalArgumentException("""
                        Expected %d columns of final detections, not %d. The metadata says the model emits rows, \
                        but the tensor looks like raw anchor predictions. Export with nms=False \
                        (https://docs.ultralytics.com/integrations/onnx#output-format) or check the metadata."""
                        .formatted(6 + extra, width));
            }
            for (int i = 0; i < count && rows.size() < config.maxDetections(); i++) {
                int row = offset + i * width;
                if (data[row + 4] <= config.confidenceThreshold()) continue;
                rows.add(java.util.Arrays.copyOfRange(data, row, row + width));
            }
            rows.sort(java.util.Comparator.comparingDouble(r -> -r[4]));
            return rows;
        }

        int channels = (int) t.shape()[1], anchors = (int) t.shape()[2];
        int classes = channels - 4 - extra;
        if (classes <= 0) throw new IllegalArgumentException("Too few channels: " + channels);
        for (int a = 0; a < anchors; a++) {
            int best = 0;
            for (int c = 1; c < classes; c++) {
                if (data[offset + (4 + c) * anchors + a] > data[offset + (4 + best) * anchors + a]) best = c;
            }
            float score = data[offset + (4 + best) * anchors + a];
            if (score <= config.confidenceThreshold()) continue;
            float cx = data[offset + a], cy = data[offset + anchors + a];
            float bw = data[offset + 2 * anchors + a], bh = data[offset + 3 * anchors + a];
            float[] row = rotated()
                    ? new float[] {cx, cy, bw, bh, score, best, data[offset + (channels - 1) * anchors + a]}
                    : new float[6 + extra];
            if (!rotated()) {
                row[0] = cx - bw / 2;
                row[1] = cy - bh / 2;
                row[2] = cx + bw / 2;
                row[3] = cy + bh / 2;
                row[4] = score;
                row[5] = best;
                for (int e = 0; e < extra; e++) row[6 + e] = data[offset + (4 + classes + e) * anchors + a];
            }
            rows.add(row);
        }
        float iou = config.iouThreshold();
        return Nms.suppress(rows, rotated()
                ? (p, q) -> RotatedIou.of(oriented(p), oriented(q)) > iou
                : (p, q) -> box(p).iou(box(q)) > iou, config.maxDetections());
    }

    static BoundingBox box(float[] row) {
        return new BoundingBox(row[0], row[1], row[2], row[3]);
    }

    static OrientedBox oriented(float[] row) {
        return new OrientedBox(row[0], row[1], row[2], row[3], row[6]);
    }

    static BoundingBox toImage(float[] row, LetterboxTransform t) {
        return new BoundingBox(t.toImageX(row[0]), t.toImageY(row[1]), t.toImageX(row[2]), t.toImageY(row[3]));
    }
}
