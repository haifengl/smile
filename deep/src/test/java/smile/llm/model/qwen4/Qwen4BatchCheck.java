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
 * The batched decode graph against single decode steps: four requests from one prefill snapshot decode different forced
 * tokens; relative L2 error of the logits of the batch against the same request decoded alone, and the time of a step.
 * Usage: {@code Qwen4BatchCheck <checkpoint> <oracle dir> <case> <steps> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4BatchCheck {
    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        int steps = Integer.parseInt(args[3]);
        Qwen4Tokenizer tok = Qwen4Tokenizer.of(args[0]);
        int[] forced = tok.encode(c.get("completion").asString());
        int b = 4;
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[4]))) {
            Qwen4Model.Session base = model.newSession(ids.length + steps + 8);
            model.forward(base, ids).close();
            Qwen4Model.Snapshot snap = model.snapshot(base);
            Qwen4Model.Session[] batch = new Qwen4Model.Session[b];
            Qwen4Model.Session[] single = new Qwen4Model.Session[b];
            for (int i = 0; i < b; i++) {
                batch[i] = model.newSession(ids.length + steps + 8);
                single[i] = model.newSession(ids.length + steps + 8);
                model.restore(snap, batch[i]);
                model.restore(snap, single[i]);
            }
            double worst = 0;
            int flips = 0;
            long tb = 0, ts = 0;
            for (int st = 0; st < steps; st++) {
                int[] tokens = new int[b];
                for (int i = 0; i < b; i++) {
                    tokens[i] = forced[(st + 7 * i) % forced.length];
                }
                long t0 = System.nanoTime();
                Tensor[] rb = model.decodeBatch(batch, tokens);
                float[][] lb = new float[b][];
                for (int i = 0; i < b; i++) {
                    lb[i] = rb[i].to(Device.CPU()).floatArray();
                }
                tb += System.nanoTime() - t0;
                t0 = System.nanoTime();
                float[][] ls = new float[b][];
                for (int i = 0; i < b; i++) {
                    ls[i] = model.forward(single[i], new int[]{tokens[i]}).to(Device.CPU()).floatArray();
                }
                ts += System.nanoTime() - t0;
                for (int i = 0; i < b; i++) {
                    double d = 0, n = 0;
                    int ia = 0, ib = 0;
                    for (int j = 0; j < ls[i].length; j++) {
                        d += (ls[i][j] - lb[i][j]) * (double) (ls[i][j] - lb[i][j]);
                        n += ls[i][j] * (double) ls[i][j];
                        if (ls[i][j] > ls[i][ia]) {
                            ia = j;
                        }
                        if (lb[i][j] > lb[i][ib]) {
                            ib = j;
                        }
                    }
                    worst = Math.max(worst, Math.sqrt(d / n));
                    if (st < 6 || st % 10 == 0) {
                        System.out.printf("   step %d row %d relL2 %.5f%n", st, i, Math.sqrt(d / n));
                    }
                    flips += ia == ib ? 0 : 1;
                }
                if (st < 6 || st % 10 == 0) {
                    System.out.printf("step %2d: batch %.1f ms, singles %.1f ms%n", st, tb / 1e6, ts / 1e6);
                }
                tb = 0;
                ts = 0;
            }
            System.out.printf("logits relL2 batch vs single: worst %.5f, argmax differs in %d of %d row-steps%n", worst, flips, steps * b);
        }
        Runtime.getRuntime().halt(0);
    }
}
