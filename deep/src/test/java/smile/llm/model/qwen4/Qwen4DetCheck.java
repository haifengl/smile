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
 * Is a prefill deterministic? The same prompt twice through a fresh request; every tapped activation (hyper-connection inputs,
 * attention / DeltaNet / MoE outputs, layer outputs) compared bit for bit; the first tap that differs. Usage:
 * {@code Qwen4DetCheck <checkpoint> <oracle dir> <case> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4DetCheck {
    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[3]))) {
            java.util.List<String> names = new java.util.ArrayList<>();
            java.util.List<float[]> first = new java.util.ArrayList<>();
            for (int run = 0; run < 5; run++) {
                final int r = run;
                final int[] k = {0};
                int[] reported = {0};
                model.tap = (n, t) -> {
                    float[] v = t.to(smile.deep.tensor.ScalarType.Float).to(Device.CPU()).floatArray();
                    if (r == 0) {
                        names.add(n);
                        first.add(v);
                        return;
                    }
                    float[] ref = first.get(k[0]);
                    String name = names.get(k[0]);
                    first.set(k[0], v);                 // the next run is compared with this one
                    k[0]++;
                    int diff = 0;
                    double worst = 0;
                    for (int i = 0; i < v.length; i++) {
                        if (Float.floatToIntBits(v[i]) != Float.floatToIntBits(ref[i])) {
                            diff++;
                            worst = Math.max(worst, Math.abs(v[i] - ref[i]));
                        }
                    }
                    if (diff > 0 && reported[0] < 6) {
                        reported[0]++;
                        System.out.printf("run %d: %-12s differs in %d of %d values (max |d| %.5f)%n", r, name, diff, v.length, worst);
                    }
                };
                Qwen4Model.Session s = model.newSession(ids.length + 8);
                model.forward(s, ids).close();
                s.close();
                if (run > 0 && reported[0] == 0) {
                    System.out.printf("run %d: all %d taps identical%n", run, names.size());
                }
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
