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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import smile.llm.ChatCompletion;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.engine.GenerationRequest;
import smile.llm.engine.InferenceEngine;

/**
 * Aggregate decode throughput of 1, 2, 4 concurrent long requests. Usage: {@code Qwen4BatchBench <checkpoint> <device> <tokens>}.
 *
 * @author Haifeng Li
 */
public class Qwen4BatchBench {
    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 8192, Byte.parseByte(args[1]));
        int maxGen = Integer.parseInt(args[2]);
        InferenceEngine engine = new InferenceEngine(m, 8, 8, 2048, 120_000, 0);
        boolean spec = args.length > 3 && args[3].equals("spec");
        engine.setMaxSpeculativeConcurrency(1);
        String[] topics = {"the history of computing", "how volcanoes form", "the rules of chess", "why the sea is salty", "the life of bees", "how bridges are built", "the origin of jazz", "how vaccines work"};
        for (int round = 0; round < 2; round++) {
            for (int n : new int[]{1, 2, 4, 6, 8}) {
                List<java.util.concurrent.CompletableFuture<ChatCompletion>> futures = new ArrayList<>();
                long t0 = System.nanoTime();
                for (int i = 0; i < n; i++) {
                    int[] p = m.encodeChat(new Message(Role.user, "Write a long, detailed essay about " + topics[i] + "."));
                    futures.add(engine.submit(GenerationRequest.ofTokens(p, maxGen, 0.0, 1.0, false, 0, null, null, spec, 2)).future());
                }
                long tokens = 0;
                for (var f : futures) {
                    tokens += f.get(900, TimeUnit.SECONDS).completionTokens().length;
                }
                double dt = (System.nanoTime() - t0) / 1e9;
                System.out.printf("round %d: %d concurrent: %d tokens in %.1f s = %.1f tok/s aggregate%n", round, n, tokens, dt, tokens / dt);
                Thread.sleep(300);
                long[] st = smile.torch.Native.cudaAllocatorStats(0);
                System.out.printf("   allocator: allocated %d MiB reserved %d MiB (free on device %d MiB)%n", st[0] >> 20, st[1] >> 20,
                        smile.torch.Native.cudaMemGetInfo(0)[0] >> 20);
            }
        }
        Runtime.getRuntime().halt(0);
    }
}
