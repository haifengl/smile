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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import smile.deep.Functional;
import smile.deep.activation.SiLU;
import smile.deep.layer.BatchNorm2dLayer;
import smile.deep.layer.Conv2dLayer;
import smile.deep.layer.Layer;
import smile.deep.layer.LayerBlock;
import smile.deep.tensor.Tensor;

/**
 * The building blocks of YOLO26. Every block takes its channel counts, kernel
 * sizes and number of repeats from the shapes of the weights it will load, so
 * one definition serves all model scales. The block and child names are those
 * of the checkpoint.
 */
final class Blocks {
    private Blocks() {
    }

    /**
     * The shapes of the weights by name, and the epsilon of batch normalization,
     * which the weights do not tell.
     */
    record Shapes(Map<String, long[]> map, double eps) {
        boolean has(String name) {
            return map.containsKey(name);
        }

        long[] get(String name) {
            long[] shape = map.get(name);
            if (shape == null) throw new IllegalArgumentException("Missing weight: " + name);
            return shape;
        }

        /** The number of consecutive children {@code path.0, path.1, ...}. */
        int count(String path) {
            int n = 0;
            while (true) {
                String prefix = path + "." + n + ".";
                if (map.keySet().stream().noneMatch(k -> k.startsWith(prefix))) return n;
                n++;
            }
        }
    }

    /** A plain convolution. Input channels follow from the weight shape. */
    static Conv2dLayer conv(Shapes s, String path, int stride, boolean depthwise) {
        long[] w = s.get(path + ".weight");
        int out = (int) w[0];
        int groups = depthwise ? out : 1;
        int kernel = (int) w[2];
        return new Conv2dLayer((int) w[1] * groups, out, kernel, stride, kernel / 2, 1, groups,
                s.has(path + ".bias"), "zeros");
    }

    /** Convolution, batch normalization and an optional SiLU. */
    static final class Conv extends LayerBlock {
        private final Conv2dLayer conv;
        private final BatchNorm2dLayer bn;
        private final SiLU act;
        final int in;
        final int out;

        Conv(Shapes s, String path, int stride, boolean activation, boolean depthwise) {
            conv = conv(s, path + ".conv", stride, depthwise);
            long[] w = s.get(path + ".conv.weight");
            out = (int) w[0];
            in = (int) w[1] * (depthwise ? out : 1);
            bn = new BatchNorm2dLayer(out, s.eps(), 0.03, true);
            act = activation ? new SiLU(false) : null;
            add("conv", conv);
            add("bn", bn);
        }

        Conv(Shapes s, String path) {
            this(s, path, 1, true, false);
        }

        @Override
        public Tensor forward(Tensor x) {
            Tensor y = bn.apply(conv.apply(x));
            return act == null ? y : act.apply(y);
        }
    }

    /** Children applied one after another, named by position. */
    static final class Sequence extends LayerBlock {
        private final List<Layer> layers = new ArrayList<>();

        Sequence append(Layer layer) {
            add(Integer.toString(layers.size()), layer);
            layers.add(layer);
            return this;
        }

        Layer at(int i) {
            return layers.get(i);
        }

        int size() {
            return layers.size();
        }

        @Override
        public Tensor forward(Tensor x) {
            for (Layer layer : layers) x = layer.apply(x);
            return x;
        }
    }

    /** Two convolutions with a residual connection when the channels allow it. */
    static final class Bottleneck extends LayerBlock {
        private final Conv cv1, cv2;

        Bottleneck(Shapes s, String path) {
            cv1 = new Conv(s, path + ".cv1");
            cv2 = new Conv(s, path + ".cv2");
            add("cv1", cv1);
            add("cv2", cv2);
        }

        @Override
        public Tensor forward(Tensor x) {
            Tensor y = cv2.apply(cv1.apply(x));
            return cv1.in == cv2.out ? x.add(y) : y;
        }
    }

    /** A cross stage partial block of bottlenecks. */
    static final class C3k extends LayerBlock {
        private final Conv cv1, cv2, cv3;
        private final Sequence m = new Sequence();

        C3k(Shapes s, String path) {
            cv1 = new Conv(s, path + ".cv1");
            cv2 = new Conv(s, path + ".cv2");
            cv3 = new Conv(s, path + ".cv3");
            for (int i = 0; i < s.count(path + ".m"); i++) m.append(new Bottleneck(s, path + ".m." + i));
            add("cv1", cv1);
            add("cv2", cv2);
            add("cv3", cv3);
            add("m", m);
        }

        @Override
        public Tensor forward(Tensor x) {
            return cv3.apply(Tensor.cat(1, m.apply(cv1.apply(x)), cv2.apply(x)));
        }
    }

    /** Splits the features, chains inner blocks on one half and concatenates every step. */
    static final class C3k2 extends LayerBlock {
        private final Conv cv1, cv2;
        private final Sequence m = new Sequence();

        C3k2(Shapes s, String path) {
            cv1 = new Conv(s, path + ".cv1");
            cv2 = new Conv(s, path + ".cv2");
            for (int i = 0; i < s.count(path + ".m"); i++) {
                String inner = path + ".m." + i;
                if (s.has(inner + ".cv3.conv.weight")) {
                    m.append(new C3k(s, inner));
                } else if (s.has(inner + ".1.attn.qkv.conv.weight")) {
                    m.append(new Sequence().append(new Bottleneck(s, inner + ".0")).append(new PsaBlock(s, inner + ".1")));
                } else {
                    m.append(new Bottleneck(s, inner));
                }
            }
            add("cv1", cv1);
            add("cv2", cv2);
            add("m", m);
        }

        @Override
        public Tensor forward(Tensor x) {
            Tensor[] halves = cv1.apply(x).chunk(2, 1);
            var parts = new ArrayList<Tensor>(List.of(halves));
            Tensor y = halves[1];
            for (int i = 0; i < m.size(); i++) {
                y = m.at(i).apply(y);
                parts.add(y);
            }
            return cv2.apply(Tensor.cat(1, parts.toArray(new Tensor[0])));
        }
    }

    /** Spatial pyramid pooling with three chained max pools. */
    static final class Sppf extends LayerBlock {
        private final Conv cv1, cv2;

        Sppf(Shapes s, String path) {
            cv1 = new Conv(s, path + ".cv1", 1, false, false);
            cv2 = new Conv(s, path + ".cv2");
            add("cv1", cv1);
            add("cv2", cv2);
        }

        @Override
        public Tensor forward(Tensor x) {
            Tensor[] parts = new Tensor[4];
            parts[0] = cv1.apply(x);
            for (int i = 1; i < 4; i++) {
                parts[i] = Functional.maxPool2d(parts[i - 1], new long[] {5, 5}, new long[] {1, 1},
                        new long[] {2, 2}, new long[] {1, 1}, false);
            }
            Tensor y = cv2.apply(Tensor.cat(1, parts));
            return cv1.in == cv2.out ? x.add(y) : y;
        }
    }

    /** Self attention over the positions of a feature map, with a depthwise position encoding. */
    static final class Attention extends LayerBlock {
        private final Conv qkv, proj, pe;
        private final int heads, keyDim, headDim;

        Attention(Shapes s, String path) {
            qkv = new Conv(s, path + ".qkv", 1, false, false);
            proj = new Conv(s, path + ".proj", 1, false, false);
            pe = new Conv(s, path + ".pe", 1, false, true);
            int channels = proj.out;
            heads = Math.max(1, channels / 64);
            headDim = channels / heads;
            keyDim = (qkv.out - channels) / (2 * heads);
            add("qkv", qkv);
            add("proj", proj);
            add("pe", pe);
        }

        @Override
        public Tensor forward(Tensor x) {
            long b = x.size(0), c = x.size(1), h = x.size(2), w = x.size(3);
            Tensor[] split = qkv.apply(x).view(b, heads, 2L * keyDim + headDim, h * w)
                    .split(new long[] {keyDim, keyDim, headDim}, 2);
            Tensor q = split[0], k = split[1], v = split[2].contiguous();
            Tensor attention = q.transpose(2, 3).matmul(k).mul((float) Math.pow(keyDim, -0.5)).softmax(-1);
            Tensor y = v.matmul(attention.transpose(2, 3)).view(b, c, h, w);
            return proj.apply(y.add(pe.apply(v.view(b, c, h, w))));
        }
    }

    /** Attention and a feed forward network, both residual. */
    static final class PsaBlock extends LayerBlock {
        private final Attention attn;
        private final Sequence ffn = new Sequence();

        PsaBlock(Shapes s, String path) {
            attn = new Attention(s, path + ".attn");
            ffn.append(new Conv(s, path + ".ffn.0"));
            ffn.append(new Conv(s, path + ".ffn.1", 1, false, false));
            add("attn", attn);
            add("ffn", ffn);
        }

        @Override
        public Tensor forward(Tensor x) {
            x = x.add(attn.apply(x));
            return x.add(ffn.apply(x));
        }
    }

    /** Runs attention blocks on half of the channels. */
    static final class C2Psa extends LayerBlock {
        private final Conv cv1, cv2;
        private final Sequence m = new Sequence();

        C2Psa(Shapes s, String path) {
            cv1 = new Conv(s, path + ".cv1");
            cv2 = new Conv(s, path + ".cv2");
            for (int i = 0; i < s.count(path + ".m"); i++) m.append(new PsaBlock(s, path + ".m." + i));
            add("cv1", cv1);
            add("cv2", cv2);
            add("m", m);
        }

        @Override
        public Tensor forward(Tensor x) {
            Tensor[] halves = cv1.apply(x).chunk(2, 1);
            return cv2.apply(Tensor.cat(1, halves[0], m.apply(halves[1])));
        }
    }
}
