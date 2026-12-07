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
 * The executor API the engine uses (bind, prefill, decodeStep, finish): does a request leave device memory behind? Usage:
 * {@code Qwen4ExecLeak <checkpoint> <device> <requests at once>}.
 *
 * @author Haifeng Li
 */
public class Qwen4ExecLeak {
    static long mib() {
        return smile.torch.Native.cudaAllocatorStats(0)[0] >> 20;
    }

    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 8192, Byte.parseByte(args[1]));
        int n = Integer.parseInt(args[2]);
        int[] prompt = m.encodeChat(new smile.llm.Message(smile.llm.Role.user, "Write a long, detailed essay about the history of computing."));
        System.out.println("loaded: " + mib() + " MiB");
        for (int it = 0; it < 6; it++) {
            int[] ids = new int[n];
            int[] last = new int[n];
            int[] pos = new int[n];
            for (int i = 0; i < n; i++) {
                ids[i] = m.bind(prompt, prompt.length + 300);
                Tensor lg = m.prefill(ids[i], prompt, 0);
                last[i] = smile.llm.engine.Sampling.sampleGreedyTokenId(lg);
                lg.close();
                pos[i] = prompt.length;
            }
            for (int step = 0; step < 15; step++) {
                Tensor lg = m.decodeStep(ids, last, pos);
                int[] next = smile.llm.engine.Sampling.sampleGreedyTokenIds(lg);
                lg.close();
                for (int i = 0; i < n; i++) {
                    last[i] = next[i];
                    pos[i]++;
                }
            }
            long during = mib();
            for (int i = 0; i < n; i++) {
                m.finish(ids[i], prompt);
            }
            System.out.printf("iteration %d: during %d MiB, after finish %d MiB%n", it, during, mib());
        }
        Runtime.getRuntime().halt(0);
    }
}
