/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.deepseek;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * Parity driver of {@link DeepSeekVision} against the reference PyTorch tower (run {@code src/test/resources/deepseek/vision_ref.py}
 * in a PyTorch image to write the data): {@code main(checkpoint, cudaDevice, dataDir)} where {@code dataDir} holds {@code meta.txt} ({@code nH nW}),
 * and little-endian float32 {@code patches.bin} (bf16 values), {@code vit.bin} and {@code aligned.bin}.
 */
public class DeepSeekVisionCheck {
    private static float[] floats(Path p) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(p)).order(ByteOrder.LITTLE_ENDIAN);
        float[] f = new float[b.remaining() / 4];
        b.asFloatBuffer().get(f);
        return f;
    }

    private static void compare(String name, float[] a, float[] ref) {
        double d = 0, n = 0, max = 0;
        for (int i = 0; i < a.length; i++) {
            double e = a[i] - ref[i];
            d += e * e;
            n += (double) ref[i] * ref[i];
            max = Math.max(max, Math.abs(e));
        }
        System.out.printf("%s: n=%d relL2=%.5f maxAbs=%.4f%n", name, a.length, Math.sqrt(d / n), max);
    }

    public static void main(String[] args) throws Exception {
        try {
            Path dir = Path.of(args[0]);
            Device dev = Device.CUDA((byte) Integer.parseInt(args[1]));
            Path data = Path.of(args[2]);
            Dsv.setDevice(dev);
            String[] meta = Files.readString(data.resolve("meta.txt")).trim().split("\\s+");
            int nH = Integer.parseInt(meta[0]), nW = Integer.parseInt(meta[1]);
            try (DeepSeekCheckpoint ck = new DeepSeekCheckpoint(dir);
                 DeepSeekVision v = new DeepSeekVision(ck, 32, 16, 10000.0, 3)) {
                float[] pf = floats(data.resolve("patches.bin"));
                Tensor patches = Tensor.of(pf, (long) nH * nW, 3, 14, 14).to(dev).to(ScalarType.BFloat16);
                Tensor vit = v.vit(patches, nH, nW);
                compare("vit", Dsv.host(vit).to(ScalarType.Float).floatArray(), floats(data.resolve("vit.bin")));
                Tensor al = v.encode(patches, nH, nW);
                System.out.println("aligned shape " + java.util.Arrays.toString(al.shape()));
                compare("aligned", Dsv.host(al).to(ScalarType.Float).floatArray(), floats(data.resolve("aligned.bin")));
            }
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}
