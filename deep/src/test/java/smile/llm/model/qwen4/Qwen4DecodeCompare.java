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
 * The decode step eager against the CUDA graph on the same forced tokens: logits difference per step.
 * Usage: {@code Qwen4DecodeCompare <checkpoint> <oracle dir> <case> <steps> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4DecodeCompare {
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
            Qwen4Model.Session a = model.newSession(ids.length + steps + 8);
            Qwen4Model.Session b = model.newSession(ids.length + steps + 8);
            model.forward(a, ids).close();
            model.forward(b, ids).close();
            for (int i = 0; i < steps; i++) {
                Qwen4Model.graphs = false;
                float[] la = model.forward(a, new int[]{forced[i]}).to(Device.CPU()).floatArray();
                Qwen4Model.graphs = true;
                float[] lb = model.forward(b, new int[]{forced[i]}).to(Device.CPU()).floatArray();
                double worst = 0;
                int aa = 0, ab = 0;
                for (int j = 0; j < la.length; j++) {
                    worst = Math.max(worst, Math.abs(la[j] - lb[j]));
                    if (la[j] > la[aa]) {
                        aa = j;
                    }
                    if (lb[j] > lb[ab]) {
                        ab = j;
                    }
                }
                System.out.printf("step %2d: max|dlogit| %.4f  argmax eager %d graph %d%s%n", i, worst, aa, ab, aa == ab ? "" : "  <-- DIFFERENT");
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
