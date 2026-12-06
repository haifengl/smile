/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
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
package smile.llm.model.qwen4;

import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.torch.Aten;

/** Small tensor helpers of the Qwen4 model (torch operators, one device). */
final class Qx {
    private Qx() { }

    private static volatile Device device = Device.CPU();

    static Device device() {
        return device;
    }

    static void setDevice(Device d) {
        device = d;
    }

    /** {@code [start, start + n)} as float32 on the device. */
    static Tensor rangeF(long start, long n) {
        float[] v = new float[(int) n];
        for (int i = 0; i < v.length; i++) {
            v[i] = start + i;
        }
        return Tensor.of(v).to(device);
    }

    /** {@code [0, n)} as int64 on the device. */
    static Tensor rangeL(long n) {
        long[] v = new long[(int) n];
        for (int i = 0; i < v.length; i++) {
            v[i] = i;
        }
        return Tensor.of(v).to(device);
    }

    static Tensor o(String op, Object... args) {
        return Aten.one(op, args);
    }

    static Tensor[] many(String op, Object... args) {
        return Aten.call(op, args);
    }

    static Tensor f32(Tensor x) {
        return x.dtype() == ScalarType.Float ? x : x.to(ScalarType.Float);
    }

    static Tensor bf16(Tensor x) {
        return x.dtype() == ScalarType.BFloat16 ? x : x.to(ScalarType.BFloat16);
    }

    static Tensor narrow(Tensor t, long dim, long start, long length) {
        return o("aten::narrow", t, dim, start, length);
    }

    static Tensor reshape(Tensor t, long... shape) {
        return o("aten::reshape", t, shape);
    }

    static Tensor cat(long dim, Tensor... ts) {
        return o("aten::cat", ts, dim);
    }

    static Tensor mul(Tensor a, Tensor b) {
        return o("aten::mul.Tensor", a, b);
    }

    static Tensor add(Tensor a, Tensor b) {
        return o("aten::add.Tensor", a, b);
    }

    static Tensor sub(Tensor a, Tensor b) {
        return o("aten::sub.Tensor", a, b);
    }

    static Tensor unsqueeze(Tensor x, long dim) {
        return o("aten::unsqueeze", x, dim);
    }

    static Tensor sigmoid(Tensor x) {
        return o("aten::sigmoid", x);
    }

    static Tensor silu(Tensor x) {
        return o("aten::silu", x);
    }

    static Tensor linear(Tensor x, Tensor w) {
        return o("aten::linear", x, w);
    }

    static Tensor contiguous(Tensor x) {
        return o("aten::contiguous", x);
    }

    /** Detaches a tensor from the scopes (it is kept for the life of the model). */
    static Tensor keep(Tensor t) {
        t.detachFromScopes();
        return t;
    }

    /** {@code x * rsqrt(mean(x^2) + eps) * (1 + w)} in float32 over groups of the last dimension, cast back to x's dtype. */
    static Tensor gemmaRms(Tensor x, Tensor onePlusW, double eps, long group) {
        long[] shape = x.shape();
        long last = shape[shape.length - 1];
        Tensor xf = f32(x);
        Tensor g = o("aten::reshape", xf, concat(shape, -1L, group));
        Tensor var = o("aten::mean.dim", mul(g, g), new long[]{-1}, true);
        Tensor n = mul(g, o("aten::rsqrt", o("aten::add.Scalar", var, eps)));
        Tensor y = mul(o("aten::reshape", n, shapeOf(shape)), onePlusW);
        return y.dtype() == x.dtype() ? y : y.to(x.dtype());
    }

    private static long[] shapeOf(long[] s) {
        return s.clone();
    }

    private static long[] concat(long[] shape, long a, long b) {
        long[] r = new long[shape.length + 1];
        System.arraycopy(shape, 0, r, 0, shape.length - 1);
        r[shape.length - 1] = a;
        r[shape.length] = b;
        return r;
    }

    /** A checkpoint tensor on the device, kept as is. */
    static Tensor load(DeepSeekCheckpoint ck, String name) {
        return keep(ck.get(name).to(device));
    }

    /** {@code 1 + w} in float32 (the Gemma norm factor), kept. */
    static Tensor gemmaWeight(DeepSeekCheckpoint ck, String name) {
        return keep(o("aten::add.Scalar", f32(ck.get(name).to(device)), 1.0));
    }
}
