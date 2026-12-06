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
 * Qwen4 through the continuous-batching {@link InferenceEngine}: several concurrent chat requests, greedy, with the
 * reasoning hidden. Usage: {@code Qwen4EngineCheck <checkpoint> <device> <max tokens>}.
 *
 * @author Haifeng Li
 */
public class Qwen4EngineCheck {
    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 8192, Byte.parseByte(args[1]));
        int maxGen = Integer.parseInt(args[2]);
        InferenceEngine engine = new InferenceEngine(m, 4, 4, 2048, 120_000, 0);
        String[] questions = {
            "What is 17 * 23 + 45? Answer with the final number only.",
            "Name the capital of France in one word.",
            "Write a Python one-liner that sums the squares of 1..10.",
            "用一句话介绍北京。",
        };
        List<int[]> prompts = new ArrayList<>();
        for (String q : questions) {
            prompts.add(m.encodeChat(new Message(Role.user, q)));
        }
        long t0 = System.nanoTime();
        List<java.util.concurrent.CompletableFuture<ChatCompletion>> futures = new ArrayList<>();
        for (int[] p : prompts) {
            futures.add(engine.submit(GenerationRequest.ofTokens(p, maxGen, 0.0, 1.0, false, 0, null, null, false, 7)).future());
        }
        long tokens = 0;
        for (int i = 0; i < futures.size(); i++) {
            ChatCompletion c = futures.get(i).get(900, TimeUnit.SECONDS);
            tokens += c.completionTokens().length;
            String text = c.content();
            int close = text.lastIndexOf("</think>");
            System.out.println("[" + i + "] " + c.reason() + " " + c.completionTokens().length + " tokens: "
                    + text.substring(close < 0 ? 0 : close + 8).replace("\n", "\\n").strip());
        }
        double dt = (System.nanoTime() - t0) / 1e9;
        System.out.printf("%d tokens of 4 concurrent requests in %.1f s (%.1f tok/s aggregate)%n", tokens, dt, tokens / dt);
        Runtime.getRuntime().halt(0);
    }
}
