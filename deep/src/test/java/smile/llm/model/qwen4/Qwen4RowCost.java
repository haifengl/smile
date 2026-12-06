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
 * Cost of one forward over N rows (the verify window of a speculative round) against one decode step.
 * Usage: {@code Qwen4RowCost <checkpoint> <oracle dir> <case> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4RowCost {
    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[3]))) {
            Qwen4Model.Session s = model.newSession(ids.length + 2000);
            model.forward(s, ids).close();
            for (boolean graph : new boolean[]{true, false}) {
                Qwen4Model.graphs = graph;
                for (int rows : new int[]{1, 2, 3, 4, 5, 8}) {
                    if (graph && rows > 1) {
                        continue;
                    }
                    int[] t = new int[rows];
                    java.util.Arrays.fill(t, ids[ids.length - 1]);
                    for (int w = 0; w < 3; w++) {
                        model.forward(s, t).to(Device.CPU()).floatArray();
                    }
                    long t0 = System.nanoTime();
                    int n = 10;
                    for (int w = 0; w < n; w++) {
                        model.forward(s, t).to(Device.CPU()).floatArray();
                    }
                    System.out.printf("graph=%b rows=%d: %.1f ms%n", graph, rows, (System.nanoTime() - t0) / 1e6 / n);
                }
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
