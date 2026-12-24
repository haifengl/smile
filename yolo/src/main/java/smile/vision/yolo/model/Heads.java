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

import smile.deep.Functional;
import smile.deep.layer.ConvTranspose2dLayer;
import smile.deep.layer.LayerBlock;
import smile.deep.layer.LinearLayer;
import smile.deep.tensor.Tensor;
import smile.vision.yolo.model.Blocks.Conv;
import smile.vision.yolo.model.Blocks.Sequence;
import smile.vision.yolo.model.Blocks.Shapes;

/** The task heads of YOLO26. Only the branches used for inference are built. */
final class Heads {
    private Heads() {
    }

    /** A head on top of the feature maps of the network. */
    abstract static class Head extends LayerBlock {
        /**
         * Returns the raw predictions. The box heads return {@code [batch, channels,
         * anchors]} with four box distances, the class scores and the extra values.
         */
        abstract Tensor[] predict(Tensor[] features);

        @Override
        public Tensor forward(Tensor input) {
            throw new UnsupportedOperationException("A head takes several feature maps");
        }
    }

    /** The one-to-one detection branches, with an optional branch of extra values per anchor. */
    static class Detect extends Head {
        private final Sequence box = new Sequence();
        private final Sequence cls = new Sequence();

        Detect(Shapes s, String path) {
            for (int l = 0; l < 3; l++) {
                String b = path + ".one2one_cv2." + l, c = path + ".one2one_cv3." + l;
                box.append(new Sequence().append(new Conv(s, b + ".0")).append(new Conv(s, b + ".1"))
                        .append(Blocks.conv(s, b + ".2", 1, false)));
                var scores = new Sequence();
                for (int i = 0; i < 2; i++) {
                    scores.append(new Sequence().append(new Conv(s, c + "." + i + ".0", 1, true, true))
                            .append(new Conv(s, c + "." + i + ".1")));
                }
                cls.append(scores.append(Blocks.conv(s, c + ".2", 1, false)));
            }
            add("one2one_cv2", box);
            add("one2one_cv3", cls);
        }

        /** Returns the extra values of one level as {@code [batch, k, height, width]}, or null. */
        Tensor extra(int level, Tensor feature) {
            return null;
        }

        @Override
        Tensor[] predict(Tensor[] features) {
            Tensor[] levels = new Tensor[features.length];
            for (int l = 0; l < features.length; l++) {
                long batch = features[l].size(0);
                Tensor boxes = box.at(l).apply(features[l]);
                Tensor scores = cls.at(l).apply(features[l]).sigmoid();
                Tensor values = extra(l, features[l]);
                Tensor[] parts = values == null ? new Tensor[] {boxes, scores} : new Tensor[] {boxes, scores, values};
                for (int i = 0; i < parts.length; i++) parts[i] = parts[i].reshape(batch, parts[i].size(1), -1);
                levels[l] = Tensor.cat(1, parts);
            }
            return new Tensor[] {Tensor.cat(2, levels)};
        }
    }

    /**
     * Detection with one more convolutional branch per anchor: the angle of an
     * oriented box, or the mask coefficients of a segmentation.
     */
    static class Extended extends Detect {
        private final Sequence branch = new Sequence();

        Extended(Shapes s, String path) {
            super(s, path);
            for (int l = 0; l < 3; l++) {
                String p = path + ".one2one_cv4." + l;
                branch.append(new Sequence().append(new Conv(s, p + ".0")).append(new Conv(s, p + ".1"))
                        .append(Blocks.conv(s, p + ".2", 1, false)));
            }
            add("one2one_cv4", branch);
        }

        @Override
        Tensor extra(int level, Tensor feature) {
            return branch.at(level).apply(feature);
        }
    }

    /** Instance segmentation: mask coefficients per anchor and shared mask prototypes. */
    static final class Segment extends Extended {
        private final Proto proto;

        Segment(Shapes s, String path) {
            super(s, path);
            proto = new Proto(s, path + ".proto");
            add("proto", proto);
        }

        @Override
        Tensor[] predict(Tensor[] features) {
            return new Tensor[] {super.predict(features)[0], proto.prototypes(features)};
        }
    }

    /** The mask prototypes from all three levels, at a quarter of the input size. */
    static final class Proto extends LayerBlock {
        private final Sequence refine = new Sequence();
        private final Conv fuse, cv1, cv2, cv3;
        private final ConvTranspose2dLayer upsample;

        Proto(Shapes s, String path) {
            for (int i = 0; i < 2; i++) refine.append(new Conv(s, path + ".feat_refine." + i));
            fuse = new Conv(s, path + ".feat_fuse");
            cv1 = new Conv(s, path + ".cv1");
            upsample = convTranspose(s, path + ".upsample");
            cv2 = new Conv(s, path + ".cv2");
            cv3 = new Conv(s, path + ".cv3");
            add("feat_refine", refine);
            add("feat_fuse", fuse);
            add("cv1", cv1);
            add("upsample", upsample);
            add("cv2", cv2);
            add("cv3", cv3);
        }

        @Override
        public Tensor forward(Tensor input) {
            throw new UnsupportedOperationException("The prototypes take several feature maps");
        }

        Tensor prototypes(Tensor[] features) {
            Tensor x = features[0];
            long[] size = {x.size(2), x.size(3)};
            for (int i = 0; i < 2; i++) {
                x = x.add(Functional.interpolate(refine.at(i).apply(features[i + 1]), size,
                        Functional.Interpolation.NEAREST, false));
            }
            return cv3.apply(cv2.apply(upsample.apply(cv1.apply(fuse.apply(x)))));
        }
    }

    private static ConvTranspose2dLayer convTranspose(Shapes s, String path) {
        long[] w = s.get(path + ".weight");
        return new ConvTranspose2dLayer((int) w[0], (int) w[1], (int) w[2], (int) w[2]);
    }

    /** Semantic segmentation: the class of every input pixel. */
    static final class Semantic extends Head {
        private final Sequence classifier = new Sequence();

        Semantic(Shapes s, String path) {
            classifier.append(new Conv(s, path + ".classifier.0"))
                    .append(Blocks.conv(s, path + ".classifier.1", 1, false));
            add("classifier", classifier);
        }

        @Override
        Tensor[] predict(Tensor[] features) {
            Tensor logits = classifier.apply(features[0]);
            long[] size = {8 * logits.size(2), 8 * logits.size(3)};
            Tensor full = Functional.interpolate(logits, size, Functional.Interpolation.BILINEAR, false);
            return new Tensor[] {full.argmax(1, false)};
        }
    }

    /** Monocular depth: fuses the levels top down and calibrates the logarithm of depth. */
    static final class Depth extends Head {
        private final Sequence proj = new Sequence();
        private final Sequence refine = new Sequence();
        private final Sequence head = new Sequence();
        private final Tensor scale, shift;

        Depth(Shapes s, String path) {
            for (int l = 0; l < 3; l++) proj.append(new Conv(s, path + ".proj." + l));
            for (int l = 0; l < 2; l++) {
                String p = path + ".refine." + l;
                refine.append(new Sequence().append(new Conv(s, p + ".0")).append(new Conv(s, p + ".1")));
            }
            head.append(new Conv(s, path + ".head.0")).append(convTranspose(s, path + ".head.1"))
                    .append(new Conv(s, path + ".head.2")).append(Blocks.conv(s, path + ".head.3", 1, false));
            add("proj", proj);
            add("refine", refine);
            add("head", head);
            scale = addBuffer("cal_a", Tensor.zeros(s.get(path + ".cal_a")));
            shift = addBuffer("cal_b", Tensor.zeros(s.get(path + ".cal_b")));
        }

        @Override
        Tensor[] predict(Tensor[] features) {
            Tensor x = proj.at(2).apply(features[2]);
            for (int l = 1; l >= 0; l--) {
                Tensor lateral = proj.at(l).apply(features[l]);
                long[] size = {lateral.size(2), lateral.size(3)};
                x = refine.at(l).apply(
                        Functional.interpolate(x, size, Functional.Interpolation.BILINEAR, true).add(lateral));
            }
            Tensor log = head.apply(x).clamp(-4, 5);
            Tensor depth = log.mul(scale).add(shift).exp();
            long[] size = {4 * depth.size(2), 4 * depth.size(3)};
            return new Tensor[] {Functional.interpolate(depth, size, Functional.Interpolation.BILINEAR, false)};
        }
    }

    /** Pose: shared features per level followed by the keypoint regression. */
    static final class Pose extends Detect {
        private final Sequence features = new Sequence();
        private final Sequence keypoints = new Sequence();

        Pose(Shapes s, String path) {
            super(s, path);
            for (int l = 0; l < 3; l++) {
                String p = path + ".one2one_cv4." + l;
                features.append(new Sequence().append(new Conv(s, p + ".0")).append(new Conv(s, p + ".1")));
                keypoints.append(Blocks.conv(s, path + ".one2one_cv4_kpts." + l, 1, false));
            }
            add("one2one_cv4", features);
            add("one2one_cv4_kpts", keypoints);
        }

        @Override
        Tensor extra(int level, Tensor feature) {
            return keypoints.at(level).apply(features.at(level).apply(feature));
        }
    }

    /** Image classification. */
    static final class Classify extends Head {
        private final Conv conv;
        private final LinearLayer linear;

        Classify(Shapes s, String path) {
            conv = new Conv(s, path + ".conv");
            long[] shape = s.get(path + ".linear.weight");
            linear = new LinearLayer((int) shape[1], (int) shape[0]);
            add("conv", conv);
            add("linear", linear);
        }

        @Override
        Tensor[] predict(Tensor[] features) {
            Tensor x = conv.apply(features[0]);
            Tensor pooled = x.reshape(x.size(0), x.size(1), -1).mean(2, false);
            return new Tensor[] {linear.apply(pooled).softmax(1)};
        }
    }
}
