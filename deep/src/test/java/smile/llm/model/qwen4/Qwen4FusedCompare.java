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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The decode step with the fused kernels against the generic operators (and the generic operators against themselves: the
 * noise floor), on the same forced tokens. Usage: {@code Qwen4FusedCompare <checkpoint> <oracle dir> <case> <steps> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4FusedCompare {
    static float[] logits(Qwen4Model model, Qwen4Model.Session s, int token) {
        return model.forward(s, new int[]{token}).to(Device.CPU()).floatArray();
    }

    static double last;

    static void compare(String name, float[] a, float[] b, double[] acc) {
        double worst = 0;
        int ia = 0, ib = 0;
        for (int j = 0; j < a.length; j++) {
            worst = Math.max(worst, Math.abs(a[j] - b[j]));
            if (a[j] > a[ia]) {
                ia = j;
            }
            if (b[j] > b[ib]) {
                ib = j;
            }
        }
        double dd = 0, nn = 0;
        for (int j = 0; j < a.length; j++) {
            dd += (a[j] - b[j]) * (double) (a[j] - b[j]);
            nn += a[j] * (double) a[j];
        }
        last = Math.sqrt(dd / nn);
        acc[0] = Math.max(acc[0], worst);
        acc[1] += ia == ib ? 0 : 1;
    }

    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        int steps = Integer.parseInt(args[3]);
        Qwen4Tokenizer tok = Qwen4Tokenizer.of(args[0]);
        int[] forced = tok.encode(c.get("completion").asString());
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[4]))) {
            Qwen4Model.Session[] ss = new Qwen4Model.Session[4];
            Qwen4Attention.fusedDecode = false;
            Qwen4Gdn.fusedDecode = false;
            ss[0] = model.newSession(ids.length + steps + 8);
            model.forward(ss[0], ids).close();
            Qwen4Model.Snapshot snap = model.snapshot(ss[0]);     // every session starts from the same prefill
            for (int i = 1; i < ss.length; i++) {
                ss[i] = model.newSession(ids.length + steps + 8);
                model.restore(snap, ss[i]);
            }
            // 0 = generic, 1 = generic again, 2 = attention fused only, 3 = both fused (gdn fused only: index 4 below)
            double[][] acc = new double[3][2];
            for (int i = 0; i < steps; i++) {
                Qwen4Attention.fusedDecode = false;
                Qwen4Gdn.fusedDecode = false;
                float[] g0 = logits(model, ss[0], forced[i]);
                float[] g1 = logits(model, ss[1], forced[i]);
                Qwen4Attention.fusedDecode = true;
                Qwen4Gdn.fusedDecode = false;
                float[] f2 = logits(model, ss[2], forced[i]);
                Qwen4Attention.fusedDecode = false;
                Qwen4Gdn.fusedDecode = true;
                float[] f3 = logits(model, ss[3], forced[i]);
                double before1 = acc[1][0], before2 = acc[2][0];
                acc[1][0] = 0;
                acc[2][0] = 0;
                compare("generic/generic", g0, g1, acc[0]);
                compare("generic/attention", g0, f2, acc[1]);
                double r1 = last;
                compare("generic/gdn", g0, f3, acc[2]);
                double r2 = last;
                if (i < 8 || i % 10 == 0) {
                    System.out.printf("step %2d: attention %.3f (relL2 %.4f)  deltanet %.3f (relL2 %.4f)%n", i, acc[1][0], r1, acc[2][0], r2);
                }
                acc[1][0] = Math.max(acc[1][0], before1);
                acc[2][0] = Math.max(acc[2][0], before2);
            }
            String[] names = {"generic vs generic (noise)", "generic vs fused attention", "generic vs fused DeltaNet"};
            for (int i = 0; i < 3; i++) {
                System.out.printf("%-30s max|dlogit| %.3f, argmax differs in %d of %d steps%n", names[i], acc[i][0], (int) acc[i][1], steps);
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
