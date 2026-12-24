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
package smile.vision.yolo.model;

import java.util.Map;
import smile.deep.Functional;
import smile.deep.layer.LayerBlock;
import smile.deep.tensor.Tensor;
import smile.vision.yolo.YoloTask;
import smile.vision.yolo.model.Blocks.Sequence;
import smile.vision.yolo.model.Blocks.Shapes;

/**
 * The YOLO26 network: a backbone, a top-down and bottom-up neck, and a task
 * head. The layers are {@code model.0}, {@code model.1}, ... as in the
 * checkpoints.
 */
public final class YoloNet extends LayerBlock {
    private final YoloTask task;
    private final Sequence layers = new Sequence();
    private final Heads.Head head;
    /** The index of the last backbone layer. */
    private final int backbone;

    /**
     * Builds the network that fits a set of weights.
     *
     * @param task the task.
     * @param weights the shapes of the weights by name.
     */
    public YoloNet(YoloTask task, Map<String, long[]> weights) {
        this.task = task;
        // Classifiers are trained with the usual epsilon, the other tasks with a larger one.
        var s = new Shapes(weights, task == YoloTask.CLASSIFY ? 1e-5 : 1e-3);
        backbone = task == YoloTask.CLASSIFY ? 9 : 10;
        int headIndex = switch (task) {
            case CLASSIFY -> 10;
            case SEMANTIC -> 17;
            default -> 23;
        };
        for (int i = 0; i < headIndex; i++) {
            String path = "model." + i;
            layers.append(switch (i) {
                case 0, 1, 3, 5, 7, 17, 20 -> new Blocks.Conv(s, path, 2, true, false);
                // Upsampling and concatenation have no weights; forward() does them.
                case 11, 12, 14, 15, 18, 21 -> new Sequence();
                default -> {
                    if (s.has(path + ".m.0.attn.qkv.conv.weight")) yield new Blocks.C2Psa(s, path);
                    if (i == 9 && s.count(path + ".m") == 0) yield new Blocks.Sppf(s, path);
                    yield new Blocks.C3k2(s, path);
                }
            });
        }
        String path = "model." + headIndex;
        head = switch (task) {
            case DETECT -> new Heads.Detect(s, path);
            case OBB -> new Heads.Extended(s, path);
            case SEGMENT -> new Heads.Segment(s, path);
            case SEMANTIC -> new Heads.Semantic(s, path);
            case DEPTH -> new Heads.Depth(s, path);
            case POSE -> new Heads.Pose(s, path);
            case CLASSIFY -> new Heads.Classify(s, path);
        };
        layers.append(head);
        add("model", layers);
    }

    /**
     * Returns the outputs of the head.
     *
     * @param x the images in NCHW order.
     * @return the raw predictions of the head.
     */
    public Tensor[] predict(Tensor x) {
        Tensor[] saved = new Tensor[backbone + 1];
        for (int i = 0; i <= backbone; i++) {
            x = layers.at(i).apply(x);
            saved[i] = x;
        }
        if (task == YoloTask.CLASSIFY) return head.predict(new Tensor[] {x});

        Tensor top4 = layers.at(13).apply(Tensor.cat(1, upsample(saved[10]), saved[6]));
        Tensor out3 = layers.at(16).apply(Tensor.cat(1, upsample(top4), saved[4]));
        if (task == YoloTask.SEMANTIC) return head.predict(new Tensor[] {out3});
        Tensor out4 = layers.at(19).apply(Tensor.cat(1, layers.at(17).apply(out3), top4));
        Tensor out5 = layers.at(22).apply(Tensor.cat(1, layers.at(20).apply(out4), saved[10]));
        return head.predict(new Tensor[] {out3, out4, out5});
    }

    private static Tensor upsample(Tensor x) {
        return Functional.interpolate(x, new long[] {2 * x.size(2), 2 * x.size(3)},
                Functional.Interpolation.NEAREST, false);
    }

    @Override
    public Tensor forward(Tensor input) {
        return predict(input)[0];
    }
}
