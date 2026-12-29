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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.Native;

import static org.junit.jupiter.api.Assertions.*;
import static smile.llm.model.mistral.Mx.*;

/** The fused kernels against the chains of operations they replace, on random inputs. Needs a GPU. */
public class Mistral5OpsTest {
    private static Device device;

    private static Tensor random(double scale, ScalarType type, long... shape) {
        var options = new Tensor.Options().device(device).dtype(ScalarType.Float);
        return o("aten::mul.Scalar", Tensor.randn(options, shape), scale).to(type);
    }

    /** The largest absolute difference relative to the largest value of {@code want}. */
    private static double error(Tensor got, Tensor want) {
        assertArrayEquals(want.shape(), got.shape());
        Tensor a = got.to(ScalarType.Float);
        Tensor b = want.to(ScalarType.Float);
        double diff = Aten.one("aten::max", o("aten::abs", sub(a, b))).doubleValue();
        return diff / Math.max(Aten.one("aten::max", o("aten::abs", b)).doubleValue(), 1e-30);
    }

    private static void check(String name, double limit, Tensor got, Tensor want) {
        assertNotNull(got, name + " is not available");
        double e = error(got, want);
        System.out.printf("%s: %.1e%n", name, e);
        assertTrue(e <= limit, name + ": " + e);
    }

    @Test
    public void testGivenRandomInputsThenFusedKernelsMatchTheComposedOperations() {
        Assumptions.assumeTrue(Device.CUDA((byte) 0).isCUDA() && smile.deep.CUDA.isAvailable()
                && "1".equals(System.getenv("MISTRAL5_OPS")), "set MISTRAL5_OPS=1 on a GPU");
        device = Device.CUDA((byte) 0);
        try (var guard = Tensor.noGradGuard()) {
            scopedAll(() -> {
                compare();
                return new Tensor[0];
            });
        }
    }

    private static void compare() {
        int t = 5, streams = 3, d = 5632;
        double eps = 1e-6;
        Tensor x = random(2, ScalarType.BFloat16, t, streams * d);
        Tensor factor = f32(bf16(sigmoid(random(1, ScalarType.Float, streams))));
        Tensor weight = random(1, ScalarType.BFloat16, d);
        Tensor s = reshape(f32(x), t, streams, d);
        Tensor mix = o("aten::sum.dim_IntList", mul(s, reshape(factor, 1, streams, 1)), new long[]{1}, false);
        check("stream read", 1e-2, Native.mistralStreamRead(x, factor, weight, eps), rms(mix, weight, eps));

        Tensor gain = random(1, ScalarType.Float, streams);
        Tensor decay = random(1, ScalarType.Float, streams);
        for (ScalarType type : new ScalarType[]{ScalarType.BFloat16, ScalarType.Float}) {
            Tensor update = random(3, type, t, d);
            Tensor next = add(mul(s, reshape(decay, 1, streams, 1)),
                    mul(unsqueeze(f32(update), 1), reshape(gain, 1, streams, 1)));
            check("stream write " + type, 1e-2, Native.mistralStreamWrite(x, update, gain, decay),
                    bf16(reshape(next, x.shape())));
        }

        Tensor h = random(20, ScalarType.BFloat16, t, d);
        Tensor clamped = o("aten::relu", mul(o("aten::tanh", mul(f32(h), 1.0 / 16)), 16.0));
        check("activation", 1e-2, Native.mistralActivation(h, 16), bf16(mul(clamped, clamped)));

        for (long group : new long[]{128, 1024}) {
            Tensor v = random(5, ScalarType.BFloat16, t, 2 * group);
            Tensor[] want = referenceFp8(v, group);
            Tensor[] got = Native.mistralFp8(v, (int) group, true);
            assertNotNull(got, "fp8 is not available");
            check("fp8 values " + group, 0, got[0], want[0]);
            check("fp8 scales " + group, 0, got[1], want[1]);
            check("fp8 round trip " + group, 0, Native.mistralFp8(v, (int) group, false)[0],
                    bf16(reshape(mul(reshape(want[0], t, 2, group), unsqueeze(want[1], -1)), t, 2 * group)));
        }

        int heads = 16, keyDim = 128, updates = 4, kernel = 3, batch = 2, steps = 3;
        long normalized = (long) heads * keyDim * (1 + updates);
        long q = normalized + (long) heads * updates * 64;
        Tensor extended = random(1, ScalarType.Float, batch, kernel - 1 + steps, q);
        Tensor conv = random(0.5, ScalarType.Float, q, kernel);
        Tensor y = mul(narrow(extended, 1, 0, steps), select(conv, 1, 0));
        for (int i = 1; i < kernel; i++) {
            y = add(y, mul(narrow(extended, 1, i, steps), select(conv, 1, i)));
        }
        y = f32(bf16(silu(reshape(o("aten::contiguous", y), batch * steps, q))));
        Tensor heads0 = reshape(narrow(y, 1, 0, normalized), batch * steps, -1, keyDim);
        Tensor ss = o("aten::sum.dim_IntList", mul(heads0, heads0), new long[]{-1}, true);
        heads0 = reshape(mul(heads0, o("aten::rsqrt", add(ss, 1e-6))), batch * steps, normalized);
        Tensor want = cat(1, heads0, narrow(y, 1, normalized, q - normalized));
        check("linear attention input", 1e-2, Native.mistralGdpInput(extended, conv, normalized, keyDim), want);

        Tensor decayLogit = random(8, ScalarType.BFloat16, t, heads);
        Tensor betaLogit = random(3, ScalarType.BFloat16, t, (long) heads * updates);
        Tensor aExp = o("aten::exp", random(1, ScalarType.Float, heads));
        Tensor bias = random(3, ScalarType.Float, heads);
        Tensor[] gates = Native.mistralGdpGates(decayLogit, aExp, bias, betaLogit, -10, updates);
        assertNotNull(gates, "gates are not available");
        Tensor v = add(f32(decayLogit), bias);
        Tensor softplus = o("aten::where.self", o("aten::le.Scalar", v, 20.0),
                o("aten::log1p", o("aten::exp", v)), v);
        Tensor rate = o("aten::clamp_min", mul(mul(aExp, softplus), -1.0), -10.0);
        check("log decay", 1e-6, select(gates[0], 1, 0), rate);
        assertEquals(0, Aten.one("aten::max", o("aten::abs", narrow(gates[0], 1, 1, updates - 1))).doubleValue());
        check("step sizes", 1e-6, gates[1],
                reshape(sigmoid(f32(betaLogit)), t, heads, updates).permute(0, 2, 1));

        int valueDim = 64;
        Tensor out = random(1, ScalarType.Float, t, heads, valueDim);
        Tensor z = random(2, ScalarType.BFloat16, t, (long) heads * valueDim);
        Tensor w = random(1, ScalarType.BFloat16, (long) heads * valueDim);
        Tensor gated = mul(bf16(out), bf16(silu(f32(reshape(z, t, heads, valueDim)))));
        check("linear attention output", 1e-2, Native.mistralGdpOutput(out, z, w, eps),
                reshape(rms(gated, reshape(w, heads, valueDim), eps), t, (long) heads * valueDim));
    }

    /** The quantization as a chain of operations. */
    private static Tensor[] referenceFp8(Tensor x, long group) {
        long[] shape = x.shape();
        Tensor g = reshape(f32(x), shape[0], shape[1] / group, group);
        Tensor amax = o("aten::amax", o("aten::abs", g), new long[]{-1}, false);
        Tensor bits = o("aten::view.dtype", o("aten::contiguous", o("aten::div.Scalar", amax, 448.0)), ScalarType.Int32);
        bits = o("aten::bitwise_and.Scalar", o("aten::add.Scalar", bits, 0x7FFFFFL), 0x7F800000L);
        Tensor scale = o("aten::view.dtype", bits, ScalarType.Float);
        Tensor inverse = o("aten::where.self", o("aten::eq.Scalar", scale, 0.0), scale, o("aten::reciprocal", scale));
        Tensor q = o("aten::clamp", mul(g, unsqueeze(inverse, -1)), -448.0, 448.0);
        q = q.to(ScalarType.Float8e4m3fn).to(ScalarType.Float);
        return new Tensor[]{reshape(q, shape), scale};
    }
}
