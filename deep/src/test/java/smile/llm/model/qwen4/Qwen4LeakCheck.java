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
 * Does a request leave device memory behind? Prefill + decode steps (+ optional speculation / batching), close, repeat; the
 * allocator's allocated MiB after every request. Usage: {@code Qwen4LeakCheck <checkpoint> <oracle dir> <case> <device> <mode>}
 * with mode {@code plain}, {@code spec} or {@code batch}.
 *
 * @author Haifeng Li
 */
public class Qwen4LeakCheck {
    static long mib() {
        return smile.torch.Native.cudaAllocatorStats(0)[0] >> 20;
    }

    public static void main(String[] args) throws Exception {
        JsonNode c = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile()).get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        String mode = args[4];
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[3]))) {
            System.out.println("loaded: " + mib() + " MiB");
            for (int it = 0; it < 6; it++) {
                int n = mode.equals("batch") ? 3 : 1;
                Qwen4Model.Session[] ss = new Qwen4Model.Session[n];
                int[] last = new int[n];
                for (int i = 0; i < n; i++) {
                    ss[i] = model.newSession(ids.length + 256);
                    float[] lg = model.forward(ss[i], ids).to(Device.CPU()).floatArray();
                    int best = 0;
                    for (int j = 1; j < lg.length; j++) {
                        if (lg[j] > lg[best]) {
                            best = j;
                        }
                    }
                    last[i] = best;
                }
                for (int step = 0; step < 12; step++) {
                    if (mode.equals("spec")) {
                        int[] got = model.speculate(ss[0], last[0], 2, 0.0, 1.0);
                        last[0] = got[got.length - 1];
                    } else if (mode.equals("batch")) {
                        Tensor[] r = model.decodeBatch(ss, last);
                        for (int i = 0; i < n; i++) {
                            r[i].close();
                        }
                    } else {
                        model.forward(ss[0], new int[]{last[0]}).close();
                    }
                }
                long during = mib();
                for (Qwen4Model.Session s : ss) {
                    s.close();
                }
                System.out.printf("iteration %d: during %d MiB, after close %d MiB%n", it, during, mib());
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
