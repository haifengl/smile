/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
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
package smile.llm.model.mistral;

import java.util.function.Supplier;
import smile.torch.Native;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.torch.Aten;
import smile.util.AutoScope;

/**
 * Tensor helpers of the Mistral 5 layers. The reference path follows the dtypes of Mistral's implementation:
 * bfloat16 products and streams, float32 norms, gates and recurrences.
 *
 * @author Haifeng Li
 */
final class Mx {
    private Mx() { }

    /** Per-stage wall time with a device sync after each stage ({@code MISTRAL5_STAGE_TIMING=1}; rank 0's thread). */
    static final boolean TIMING = "1".equals(System.getenv("MISTRAL5_STAGE_TIMING"));
    static final java.util.Map<String, long[]> STAGES = new java.util.concurrent.ConcurrentSkipListMap<>();
    private static final ThreadLocal<long[]> STAGE_CLOCK = ThreadLocal.withInitial(() -> new long[1]);

    /** Waits for the device and charges the time since the previous stage to {@code name}. */
    static void stage(String name, Tensor t) {
        if (TIMING) {
            Aten.one("aten::sum", t).doubleValue();
            long now = System.nanoTime();
            long[] last = STAGE_CLOCK.get();
            if (last[0] != 0 && name != null) {
                long[] acc = STAGES.computeIfAbsent(name, k -> new long[2]);
                synchronized (acc) {
                    acc[0] += now - last[0];
                    acc[1]++;
                }
            }
            last[0] = System.nanoTime();
        }
    }

    static Tensor o(String op, Object... args) {
        return Aten.one(op, args);
    }

    static Tensor zeros(Device device, long... shape) {
        return Tensor.zeros(new Tensor.Options().dtype(ScalarType.Float).device(device), shape);
    }

    static Tensor f32(Tensor x) {
        return x.dtype() == ScalarType.Float ? x : x.to(ScalarType.Float);
    }

    static Tensor bf16(Tensor x) {
        return x.dtype() == ScalarType.BFloat16 ? x : x.to(ScalarType.BFloat16);
    }

    static Tensor linear(Tensor x, Tensor w) {
        return o("aten::linear", x, w);
    }

    static Tensor mul(Tensor a, Tensor b) {
        return o("aten::mul.Tensor", a, b);
    }

    static Tensor mul(Tensor a, double b) {
        return o("aten::mul.Scalar", a, b);
    }

    static Tensor add(Tensor a, Tensor b) {
        return o("aten::add.Tensor", a, b);
    }

    static Tensor add(Tensor a, double b) {
        return o("aten::add.Scalar", a, b);
    }

    static Tensor sub(Tensor a, Tensor b) {
        return o("aten::sub.Tensor", a, b);
    }

    static Tensor reshape(Tensor x, long... shape) {
        return o("aten::reshape", x, shape);
    }

    static Tensor narrow(Tensor x, long dim, long start, long length) {
        return o("aten::narrow", x, dim, start, length);
    }

    static Tensor select(Tensor x, long dim, long index) {
        return o("aten::select.int", x, dim, index);
    }

    static Tensor unsqueeze(Tensor x, long dim) {
        return o("aten::unsqueeze", x, dim);
    }

    static Tensor cat(long dim, Tensor... ts) {
        return o("aten::cat", ts, dim);
    }

    static Tensor stack(long dim, Tensor... ts) {
        return o("aten::stack", ts, dim);
    }

    static Tensor sigmoid(Tensor x) {
        return o("aten::sigmoid", x);
    }

    static Tensor silu(Tensor x) {
        return o("aten::silu", x);
    }

    static Tensor einsum(String equation, Tensor a, Tensor b) {
        return o("aten::einsum", equation, new Tensor[]{a, b});
    }

    /** RMS norm over the last dimension, computed in float32, returned in bfloat16. */
    static Tensor rms(Tensor x, Tensor weight, double eps) {
        Tensor f = f32(x);
        Tensor var = o("aten::mean.dim", mul(f, f), new long[]{-1}, true);
        Tensor y = mul(f, o("aten::rsqrt", add(var, eps)));
        return bf16(mul(y, f32(weight)));
    }

    /** {@code relu(16 tanh(x / 16))^2} in float32, returned in bfloat16. */
    static Tensor activation(Tensor x, double clamp) {
        if (FUSED) {
            Tensor fused = Native.mistralActivation(x, clamp);
            if (fused != null) {
                return fused;
            }
        }
        Tensor y = mul(o("aten::tanh", mul(f32(x), 1.0 / clamp)), clamp);
        y = o("aten::relu", y);
        return bf16(mul(y, y));
    }

    /**
     * Fake-quantizes the last dimension to e4m3 with one power-of-two scale per group of {@code group} values.
     *
     * @return the float32 quantized values (same shape as {@code x}) and the scales {@code [..., groups]}.
     */
    static Tensor[] fp8(Tensor x, long group) {
        if (FUSED) {
            Tensor[] fused = Native.mistralFp8(x, (int) group, true);
            if (fused != null) {
                return fused;
            }
        }
        long[] shape = x.shape();
        long[] grouped = java.util.Arrays.copyOf(shape, shape.length + 1);
        grouped[shape.length - 1] = shape[shape.length - 1] / group;
        grouped[shape.length] = group;
        Tensor g = reshape(f32(x), grouped);
        Tensor amax = o("aten::amax", o("aten::abs", g), new long[]{-1}, false);
        // the power of two at or above amax / 448 (0 for 0)
        Tensor bits = o("aten::view.dtype", o("aten::contiguous", o("aten::div.Scalar", amax, 448.0)), ScalarType.Int32);
        bits = o("aten::bitwise_and.Scalar", o("aten::add.Scalar", bits, 0x7FFFFFL), 0x7F800000L);
        Tensor scale = o("aten::view.dtype", bits, ScalarType.Float);
        Tensor inverse = o("aten::where.self", o("aten::eq.Scalar", scale, 0.0), scale, o("aten::reciprocal", scale));
        Tensor q = o("aten::clamp", mul(g, unsqueeze(inverse, -1)), -448.0, 448.0);
        q = q.to(ScalarType.Float8e4m3fn).to(ScalarType.Float);
        return new Tensor[]{reshape(q, shape), scale};
    }

    /** {@link #fp8} followed by dequantization. */
    static Tensor fp8RoundTrip(Tensor x, long group) {
        if (FUSED) {
            Tensor[] fused = Native.mistralFp8(x, (int) group, false);
            if (fused != null) {
                return fused[0];        // in bfloat16, which holds fp8 values exactly
            }
        }
        Tensor[] q = fp8(x, group);
        long[] shape = x.shape();
        long[] grouped = java.util.Arrays.copyOf(shape, shape.length + 1);
        grouped[shape.length - 1] = shape[shape.length - 1] / group;
        grouped[shape.length] = group;
        return reshape(mul(reshape(q[0], grouped), unsqueeze(q[1], -1)), shape);
    }

    /**
     * Whether chains of small operations run on fused kernels: where the native library has them, unless
     * {@code SMILE_MISTRAL_REFERENCE_OPS=1}.
     */
    static final boolean FUSED = !"1".equals(System.getenv("SMILE_MISTRAL_REFERENCE_OPS"))
            && smile.torch.Native.mistralOpsAvailable();

    /** Collects the tensors kept while a model loads on this thread, which the model has to close. */
    static final ThreadLocal<java.util.List<Tensor>> OWNED = new ThreadLocal<>();

    /** Keeps a long-lived tensor out of every scope. */
    static Tensor keep(Tensor t) {
        t.detachFromScopes();
        java.util.List<Tensor> owned = OWNED.get();
        if (owned != null) {
            owned.add(t);
        }
        return t;
    }

    /** Loads a tensor to a device as stored; the caller's scope owns it. */
    static Tensor load(DeepSeekCheckpoint ck, String name, Device device) {
        Tensor t = ck.get(name);
        return device.isCUDA() ? t.to(device) : t;
    }

    /** {@link #load}, kept: a model weight. */
    static Tensor weight(DeepSeekCheckpoint ck, String name, Device device) {
        return scoped(() -> load(ck, name, device));
    }

    /** Builds a long-lived tensor, freeing the temporaries at once. */
    static Tensor scoped(Supplier<Tensor> build) {
        return keep(scopedAll(() -> new Tensor[]{build.get()})[0]);
    }

    /** Runs a step in its own scope; only the returned tensors survive into the caller's scope. */
    static Tensor[] scopedAll(Supplier<Tensor[]> step) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor[] r = step.get();
            for (Tensor t : r) {
                t.promoteToParent();
            }
            return r;
        } finally {
            Tensor.pop();
        }
    }
}
