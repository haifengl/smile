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

import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.engine.Sampling;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The fused prefill of the looped Inkling-2-Mini against the reference prefill, on a slice of {@code INKLING_LAYERS} layers
 * (default 12, the smallest looped slice): a long prompt goes in chunks (the last one has far keys, so the global layers use the
 * flash attention), and the logits of its last row and of four tokens decoded after each path must agree.
 *
 * <p>Opt-in, GPU: {@code INKLING_CKPT}, {@code INKLING_DEVICE}, {@code INKLING_LAYERS}, {@code INKLING_PROMPT_LEN} (default 6000).
 *
 * @author Haifeng Li
 */
public class InklingLoopPrefillTest {
    private static double tv(float[] a, float[] b) {
        double ma = Double.NEGATIVE_INFINITY, mb = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < a.length; i++) {
            ma = Math.max(ma, a[i]);
            mb = Math.max(mb, b[i]);
        }
        double sa = 0, sb = 0;
        for (int i = 0; i < a.length; i++) {
            sa += Math.exp(a[i] - ma);
            sb += Math.exp(b[i] - mb);
        }
        double d = 0;
        for (int i = 0; i < a.length; i++) {
            d += Math.abs(Math.exp(a[i] - ma) / sa - Math.exp(b[i] - mb) / sb);
        }
        return d / 2;
    }

    @Test
    public void testGivenLoopedSliceWhenPrefilledByBothPathsThenLogitsAgree() throws Exception {
        String ckpt = System.getenv("INKLING_CKPT");
        Assumptions.assumeTrue(ckpt != null && InklingKernels.ENABLED, "set INKLING_CKPT");
        byte device = Byte.parseByte(System.getenv().getOrDefault("INKLING_DEVICE", "0"));
        int layers = Integer.parseInt(System.getenv().getOrDefault("INKLING_LAYERS", "12"));
        int length = Integer.parseInt(System.getenv().getOrDefault("INKLING_PROMPT_LEN", "6000"));
        int chunk = Integer.parseInt(System.getenv().getOrDefault("INKLING_CHUNK", "2000"));
        try (Inkling model = Inkling.build(ckpt, layers, length + 256, device)) {
            StringBuilder text = new StringBuilder();
            java.util.Random random = new java.util.Random(5);
            String[] words = "river stone market harbor winter copper lantern orchard signal paper window garden engine meadow bridge valley timber silver cloud thunder"
                    .split(" ");
            int[] ids = new int[0];
            while (ids.length < length) {
                for (int i = 0; i < 400; i++) {
                    text.append(words[random.nextInt(words.length)]).append(i % 9 == 8 ? ". " : " ");
                }
                ids = model.encodeChat(new Message[]{new Message(Role.user, List.of(new TextPart(text.toString())))}, ChatOptions.NONE);
            }
            int[] prompt = java.util.Arrays.copyOf(ids, length);
            float[][] last = new float[3][];
            float[][][] after = new float[3][4][];
            double[] secs = new double[3];
            for (int mode = 0; mode < 3; mode++) {
                // mode 2: the reference path again with other chunk boundaries (the noise floor of a prefill)
                InklingKernels.prefill = mode == 1;
                InklingKernels.prefillLooped = mode == 1;
                int step = mode == 2 ? chunk * 5 / 6 : chunk;
                int id = model.bind(prompt, length + 64);
                long t0 = System.nanoTime();
                Tensor logits = null;
                for (int from = 0; from < length; from += step) {
                    int to = Math.min(length, from + step);
                    logits = model.prefillChunk(id, prompt, from, to);
                    if (to < length && logits != null) {
                        logits.close();
                    }
                }
                secs[mode] = (System.nanoTime() - t0) / 1e9;
                last[mode] = logits.to(Device.CPU()).floatArray();
                int token = Sampling.sampleTokenIds(logits, 0.0, 1.0)[0];
                logits.close();
                for (int k = 0; k < 4; k++) {
                    try (Tensor lg = model.decodeStep(new int[]{id}, new int[]{token}, new int[]{length + k})) {
                        after[mode][k] = lg.to(Device.CPU()).floatArray();
                        token = Sampling.sampleTokenIds(lg, 0.0, 1.0)[0];
                    }
                }
                model.evict(id);
            }
            InklingKernels.prefill = InklingKernels.ENABLED;
            InklingKernels.prefillLooped = true;
            double tvLast = tv(last[0], last[1]);
            System.out.printf("looped prefill, %d layers, %d tokens in chunks of %d: reference %.2f s (%.0f tok/s), fused %.2f s (%.0f tok/s); "
                    + "logits TV %.4f%n", layers, length, chunk, secs[0], length / secs[0], secs[1], length / secs[1], tvLast);
            double worst = 0;
            for (int k = 0; k < 4; k++) {
                worst = Math.max(worst, tv(after[0][k], after[1][k]));
            }
            System.out.printf("decoded after prefill: worst TV %.4f; noise floor (reference, other chunks): logits TV %.4f%n", worst, tv(last[0], last[2]));
            assertTrue(tvLast < 0.15, "fused prefill logits diverge: TV " + tvLast);
            assertTrue(worst < 0.15, "the state left by the fused prefill diverges: TV " + worst);
        }
    }
}
