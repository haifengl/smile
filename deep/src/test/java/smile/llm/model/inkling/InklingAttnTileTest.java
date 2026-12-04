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
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The query-blocked prefill attention kernel against the row kernel: the same prompt goes through both in chunks (so the global
 * layers have keys behind the chunk, with and without the flash segment) and the attention outputs of the first layer
 * applications (identical inputs up to the first rounding differences) must agree.
 *
 * <p>Opt-in, GPU: {@code INKLING_CKPT}, {@code INKLING_DEVICE}, {@code INKLING_LAYERS} (default 12), {@code INKLING_PROMPT_LEN} (default 7000).
 *
 * @author Haifeng Li
 */
public class InklingAttnTileTest {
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
        Assumptions.assumeTrue(ckpt != null && InklingKernels.ENABLED, "set INKLING_CKPT");
        byte device = Byte.parseByte(System.getenv().getOrDefault("INKLING_DEVICE", "0"));
        int layers = Integer.parseInt(System.getenv().getOrDefault("INKLING_LAYERS", "12"));
        int length = Integer.parseInt(System.getenv().getOrDefault("INKLING_PROMPT_LEN", "7000"));
        int chunk = 2000;
        try (Inkling model = Inkling.build(ckpt, layers, length + 256, device)) {
            StringBuilder text = new StringBuilder();
            java.util.Random random = new java.util.Random(9);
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
            @SuppressWarnings("unchecked")
            Map<String, float[]>[] taps = new Map[2];
            double[] secs = new double[2];
            try {
                for (int mode = 0; mode < 2; mode++) {
                    InklingKernels.attnTile = mode == 1;
                    Map<String, float[]> got = new HashMap<>();
                    taps[mode] = got;
                    int id = model.bind(prompt, length + 64);
                    long t0 = System.nanoTime();
                    for (int from = 0; from < length; from += chunk) {
                        int to = Math.min(length, from + chunk);
                        boolean lastChunk = to == length;
                        // the attention outputs of the last chunk's first applications
                        InklingDebug.hook = lastChunk ? (name, t) -> {
                            if (name.startsWith("attn.")) {
                                got.put(name, t.to(Device.CPU()).to(ScalarType.Float).floatArray());
                            }
                        } : null;
                        Tensor logits = model.prefillChunk(id, prompt, from, to);
                        if (logits != null) {
                            logits.close();
                        }
                    }
                    InklingDebug.hook = null;
                    secs[mode] = (System.nanoTime() - t0) / 1e9;
                    model.evict(id);
                }
            } finally {
                InklingKernels.attnTile = true;
                InklingDebug.hook = null;
            }
            double worst = 0;
            for (int app = 0; app < 12; app++) {
                float[] a = taps[0].get("attn." + app), b = taps[1].get("attn." + app);
                if (a == null || b == null) {
                    continue;
                }
                double e = relRms(b, a);
                System.out.printf("application %2d: attention output rel rms %.5f%n", app, e);
                if (app < 4) {
                    worst = Math.max(worst, e);
                }
            }
            System.out.printf("prefill of %d tokens: row kernel %.2f s, tile kernel %.2f s%n", length, secs[0], secs[1]);
            assertTrue(worst < 0.02, "the tile kernel's attention output differs from the row kernel's: rel rms " + worst);
        }
    }
}
