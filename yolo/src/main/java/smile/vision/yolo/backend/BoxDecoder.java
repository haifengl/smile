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
package smile.vision.yolo.backend;

import java.util.Comparator;
import java.util.PriorityQueue;
import smile.vision.yolo.YoloTask;

/**
 * Turns the raw values of the box heads into the best {@code k} objects. The
 * input is {@code [batch, 4 + classes + extra, anchors]}: distances from the
 * anchor to the box edges in cells, class probabilities, and extra values. The
 * anchors are the cells of the maps at strides 8, 16 and 32.
 */
final class BoxDecoder {
    private static final int[] STRIDES = {8, 16, 32};
    /** The number of objects an end-to-end head returns. */
    private static final int TOP = 300;

    private BoxDecoder() {
    }

    private record Candidate(float score, int anchor, int classId) {
    }

    static RawTensor decode(RawTensor raw, long[] inputShape, YoloTask task, int dims, int extra) {
        int batch = (int) raw.shape()[0], channels = (int) raw.shape()[1], anchors = (int) raw.shape()[2];
        float[] centerX = new float[anchors], centerY = new float[anchors], stride = new float[anchors];
        int n = 0;
        for (int s : STRIDES) {
            int height = (int) inputShape[2] / s, width = (int) inputShape[3] / s;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++, n++) {
                    centerX[n] = x + 0.5f;
                    centerY[n] = y + 0.5f;
                    stride[n] = s;
                }
            }
        }
        if (n != anchors) throw new IllegalStateException("Expected " + n + " anchors, not " + anchors);

        int classes = channels - 4 - extra;
        int columns = 6 + extra;
        int top = Math.min(TOP, anchors);
        float[] result = new float[batch * top * columns];
        float[] data = raw.data();
        for (int b = 0; b < batch; b++) {
            int base = b * channels * anchors;
            // First the best anchors by their best class, then the best (anchor, class) pairs among them.
            var best = new PriorityQueue<Candidate>(Comparator.comparingDouble(Candidate::score));
            for (int a = 0; a < anchors; a++) {
                float score = 0;
                for (int c = 0; c < classes; c++) score = Math.max(score, data[base + (4 + c) * anchors + a]);
                offer(best, new Candidate(score, a, 0), top);
            }
            var pairs = new PriorityQueue<Candidate>(Comparator.comparingDouble(Candidate::score));
            for (Candidate candidate : best) {
                for (int c = 0; c < classes; c++) {
                    offer(pairs, new Candidate(data[base + (4 + c) * anchors + candidate.anchor], candidate.anchor, c), top);
                }
            }
            for (int i = pairs.size() - 1; i >= 0; i--) {
                Candidate pair = pairs.poll();
                int a = pair.anchor, at = (b * top + i) * columns;
                float l = data[base + a], t = data[base + anchors + a];
                float r = data[base + 2 * anchors + a], u = data[base + 3 * anchors + a];
                float ax = centerX[a], ay = centerY[a], s = stride[a];
                result[at + 4] = pair.score;
                result[at + 5] = pair.classId;
                if (task == YoloTask.OBB) {
                    float angle = data[base + (channels - 1) * anchors + a];
                    double cos = Math.cos(angle), sin = Math.sin(angle);
                    float x = (r - l) / 2, y = (u - t) / 2;
                    result[at] = (float) (x * cos - y * sin + ax) * s;
                    result[at + 1] = (float) (x * sin + y * cos + ay) * s;
                    result[at + 2] = (l + r) * s;
                    result[at + 3] = (t + u) * s;
                    result[at + 6] = angle;
                } else {
                    result[at] = (ax - l) * s;
                    result[at + 1] = (ay - t) * s;
                    result[at + 2] = (ax + r) * s;
                    result[at + 3] = (ay + u) * s;
                }
                if (task == YoloTask.POSE) {
                    for (int e = 0; e < extra; e++) {
                        float v = data[base + (4 + classes + e) * anchors + a];
                        result[at + 6 + e] = switch (e % dims) {
                            case 0 -> (v + ax) * s;
                            case 1 -> (v + ay) * s;
                            default -> (float) (1 / (1 + Math.exp(-v)));
                        };
                    }
                } else if (task == YoloTask.SEGMENT) {
                    for (int e = 0; e < extra; e++) result[at + 6 + e] = data[base + (4 + classes + e) * anchors + a];
                }
            }
        }
        return new RawTensor(raw.name(), new long[] {batch, top, columns}, result);
    }

    private static void offer(PriorityQueue<Candidate> queue, Candidate candidate, int size) {
        if (queue.size() < size) {
            queue.add(candidate);
        } else if (candidate.score > queue.peek().score) {
            queue.poll();
            queue.add(candidate);
        }
    }
}
