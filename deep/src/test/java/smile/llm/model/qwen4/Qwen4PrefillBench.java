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
 * Prefill time and last-row logits of a long prompt (the oracle case repeated up to a length).
 * Usage: {@code Qwen4PrefillBench <checkpoint> <oracle dir> <case> <length> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4PrefillBench {
    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int n = Integer.parseInt(args[3]);
        int[] ids = new int[n];
        int m = c.get("ids").size();
        for (int i = 0; i < n; i++) {
            ids[i] = c.get("ids").get(i % m).asInt();
        }
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[4]))) {
            for (int rep = 0; rep < 1; rep++) {
                Qwen4Model.Session s = model.newSession(n + 16);
                long t0 = System.nanoTime();
                float[] lg = model.forward(s, ids).to(Device.CPU()).floatArray();
                double sec = (System.nanoTime() - t0) / 1e9;
                Integer[] top = new Integer[lg.length];
                for (int i = 0; i < top.length; i++) {
                    top[i] = i;
                }
                java.util.Arrays.sort(top, (a, b) -> Float.compare(lg[b], lg[a]));
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < 5; i++) {
                    sb.append(String.format(" %d:%.3f", top[i], lg[top[i]]));
                }
                System.out.printf("prefill %d tokens %.2f s (%.0f tok/s) top5%s%n", n, sec, n / sec, sb);
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
