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

import java.nio.file.Path;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The verify window against sequential decode steps: the logits of every row, the state after committing a prefix (the
 * next step after the commit), and the time of the window. Usage:
 * {@code Qwen4VerifyCheck <checkpoint> <oracle dir> <case> <rows> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4VerifyCheck {
    static double rel(float[] a, float[] b) {
        double d = 0, n = 0;
        for (int i = 0; i < a.length; i++) {
            d += (a[i] - b[i]) * (double) (a[i] - b[i]);
            n += a[i] * (double) a[i];
        }
        return Math.sqrt(d / n);
    }

    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        int rows = Integer.parseInt(args[3]);
        Qwen4Tokenizer tok = Qwen4Tokenizer.of(args[0]);
        int[] forced = tok.encode(c.get("completion").asString());
        int vocab;
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[4]))) {
            vocab = model.modelArgs().vocabSize();
            Qwen4Model.Session base = model.newSession(ids.length + 128);
            model.forward(base, ids).close();
            Qwen4Model.Snapshot snap = model.snapshot(base);
            int[] window = java.util.Arrays.copyOfRange(forced, 0, rows);
            int next = forced[rows];
            for (int m = 0; m < rows; m++) {
                Qwen4Model.Session a = model.newSession(ids.length + 128);
                Qwen4Model.Session b = model.newSession(ids.length + 128);
                model.restore(snap, a);
                model.restore(snap, b);
                float[][] seq = new float[rows][];
                for (int i = 0; i < rows; i++) {
                    seq[i] = model.forward(b, new int[]{window[i]}).to(Device.CPU()).floatArray();
                    if (i == m) {
                        break;
                    }
                }
                // twice: the first run is eager, the second captures the graph, the third replays it
                for (int pass = 0; pass < 3; pass++) {
                    Qwen4Model.Session a2 = pass == 0 ? a : model.newSession(ids.length + 128);
                    if (pass > 0) {
                        model.restore(snap, a2);
                        a2 = a2;
                    }
                    Tensor lg = model.verify(a2, window);
                    float[] all = lg.to(Device.CPU()).floatArray();
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i <= m; i++) {
                        sb.append(String.format(" %.4f", rel(seq[i], java.util.Arrays.copyOfRange(all, i * vocab, (i + 1) * vocab))));
                    }
                    model.commit(a2, m);
                    float[] after = model.forward(a2, new int[]{next}).to(Device.CPU()).floatArray();
                    if (pass == 0) {
                        // the sequential reference: finish the window prefix, then the same next token
                        // (b stopped at row m)
                    }
                    float[] refAfter = model.forward(b, new int[]{next}).to(Device.CPU()).floatArray();
                    System.out.printf("commit %d pass %d: row relL2%s; next step after commit relL2 %.4f%n", m, pass, sb, rel(refAfter, after));
                    if (pass < 2) {
                        // a fresh reference at the same point for the next pass
                        b.close();
                        b = model.newSession(ids.length + 128);
                        model.restore(snap, b);
                        for (int i = 0; i <= m; i++) {
                            model.forward(b, new int[]{window[i]}).close();
                        }
                    }
                }
            }
            Qwen4Model.Session t = model.newSession(ids.length + 512);
            model.restore(snap, t);
            model.verify(t, window).close();
            model.commit(t, rows - 1);
            model.verify(t, window).close();
            model.commit(t, rows - 1);
            long t0 = System.nanoTime();
            int n = 20;
            for (int i = 0; i < n; i++) {
                model.verify(t, window).to(Device.CPU()).floatArray();
                model.commit(t, rows - 1);
            }
            System.out.printf("verify window of %d rows (graph, logits read back): %.1f ms%n", rows, (System.nanoTime() - t0) / 1e6 / n);
        }
        Runtime.getRuntime().halt(0);
    }
}
