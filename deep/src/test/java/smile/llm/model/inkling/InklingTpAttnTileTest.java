/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.inkling;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The query-blocked prefill attention kernel against the row kernel on the sharded model (6 query heads per KV head on every
 * rank): the same prompt goes through both in chunks, and the attention outputs of the first layer applications on rank 0 must
 * agree up to rounding.
 *
 * <p>Opt-in, GPU: {@code INKLING_CKPT}, {@code INKLING_TP}, {@code INKLING_LAYERS} (default 6), {@code INKLING_PROMPT_LEN} (default 7000).
 *
 * @author Haifeng Li
 */
public class InklingTpAttnTileTest {
    private static double relRms(float[] a, float[] b) {
        double num = 0, den = 0;
        for (int i = 0; i < a.length; i++) {
            double d = a[i] - b[i];
            num += d * d;
            den += (double) b[i] * b[i];
        }
        return Math.sqrt(num / Math.max(den, 1e-30));
    }

    @Test
    public void testGivenSamePromptWhenPrefilledByBothKernelsThenAttentionOutputsAgree() throws Exception {
        String ckpt = System.getenv("INKLING_CKPT");
        String tp = System.getenv("INKLING_TP");
        Assumptions.assumeTrue(ckpt != null && tp != null && InklingKernels.ENABLED, "set INKLING_CKPT and INKLING_TP");
        int layers = Integer.parseInt(System.getenv().getOrDefault("INKLING_LAYERS", "6"));
        int length = Integer.parseInt(System.getenv().getOrDefault("INKLING_PROMPT_LEN", "7000"));
        int chunk = 2000;
        String[] ids = tp.split(",");
        byte[] devices = new byte[ids.length];
        for (int i = 0; i < devices.length; i++) {
            devices[i] = Byte.parseByte(ids[i].trim());
        }
        InklingModelArgs args = InklingModelArgs.fromCheckpoint(ckpt, length + 256).withLayers(layers, 1);
        InklingRanks ranks = InklingRanks.load(ckpt, args, devices);
        try {
            InklingTokenizer tokenizer = InklingTokenizer.of(ckpt);
            StringBuilder text = new StringBuilder();
            java.util.Random random = new java.util.Random(9);
            String[] words = "river stone market harbor winter copper lantern orchard signal paper window garden engine meadow bridge valley timber silver cloud thunder"
                    .split(" ");
            int[] enc = new int[0];
            while (enc.length < length) {
                for (int i = 0; i < 400; i++) {
                    text.append(words[random.nextInt(words.length)]).append(i % 9 == 8 ? ". " : " ");
                }
                enc = tokenizer.encodeWithSpecials(text.toString());
            }
            long[] prompt = new long[length];
            for (int i = 0; i < length; i++) {
                prompt[i] = enc[i];
            }
            @SuppressWarnings("unchecked")
            Map<String, float[]>[] taps = new Map[2];
            double[] secs = new double[2];
            try {
                for (int mode = 0; mode < 2; mode++) {
                    InklingKernels.attnTile = mode == 1;
                    Map<String, float[]> got = new HashMap<>();
                    taps[mode] = got;
                    InklingState[] st = ranks.newStates(length + 64);
                    long t0 = System.nanoTime();
                    for (int from = 0; from < length; from += chunk) {
                        int to = Math.min(length, from + chunk);
                        boolean lastChunk = to == length;
                        InklingDebug.hook = lastChunk ? (name, t) -> {
                            if (Thread.currentThread().getName().endsWith("rank-0") && name.startsWith("attn.")) {
                                got.put(name, t.to(Device.CPU()).to(ScalarType.Float).floatArray());
                            }
                        } : null;
                        Tensor logits = ranks.forward(st, java.util.Arrays.copyOfRange(prompt, from, to), lastChunk ? null : new int[0], null);
                        if (logits != null) {
                            logits.close();
                        }
                    }
                    InklingDebug.hook = null;
                    secs[mode] = (System.nanoTime() - t0) / 1e9;
                    for (InklingState s : st) {
                        s.close();
                    }
                }
            } finally {
                InklingKernels.attnTile = true;
                InklingDebug.hook = null;
            }
            double worst = 0;
            for (int app = 0; app < layers; app++) {
                float[] a = taps[0].get("attn." + app), b = taps[1].get("attn." + app);
                if (a == null || b == null) {
                    continue;
                }
                double e = relRms(b, a);
                System.out.printf("application %2d: attention output rel rms %.5f%n", app, e);
                worst = Math.max(worst, e);
            }
            System.out.printf("prefill of %d tokens: row kernel %.2f s, tile kernel %.2f s%n", length, secs[0], secs[1]);
            assertTrue(worst < 0.03, "the tile kernel's attention output differs from the row kernel's: rel rms " + worst);
        } finally {
            ranks.close();
        }
    }
}
