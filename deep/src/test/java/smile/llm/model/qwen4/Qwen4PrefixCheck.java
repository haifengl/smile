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

import java.util.concurrent.TimeUnit;
import smile.llm.ChatCompletion;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.engine.GenerationRequest;
import smile.llm.engine.InferenceEngine;

/**
 * Prefix reuse of {@link Qwen4}: the same long document asked two different questions, then the first question again.
 * Usage: {@code Qwen4PrefixCheck <checkpoint> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4PrefixCheck {
    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 16384, Byte.parseByte(args[1]));
        InferenceEngine engine = new InferenceEngine(m, 2, 2, 2048, 120_000, 0);
        StringBuilder doc = new StringBuilder();
        for (int i = 0; i < 400; i++) {
            doc.append("Record ").append(i).append(": the code word for item ").append(i).append(" is w")
                    .append(String.format("%04d", (i * 7919 + 13) % 9973)).append(".\n");
        }
        String[] questions = {"What is the code word for item 123?", "What is the code word for item 321?", "What is the code word for item 123?"};
        for (int round = 0; round < questions.length; round++) {
            int[] prompt = m.encodeChat(new Message(Role.user, doc + "\n" + questions[round] + " Answer with the code word only."));
            long t0 = System.nanoTime();
            ChatCompletion c = engine.submit(GenerationRequest.ofTokens(prompt, 300, 0.0, 1.0, false, 0, null, null, false, 7))
                    .future().get(600, TimeUnit.SECONDS);
            String text = c.content();
            int close = text.lastIndexOf("</think>");
            System.out.printf("round %d: %d prompt tokens, %.2f s, %d tokens: %s%n", round, prompt.length, (System.nanoTime() - t0) / 1e9,
                    c.completionTokens().length, text.substring(close < 0 ? 0 : close + 8).replace("\n", "\\n").strip());
        }
        Runtime.getRuntime().halt(0);
    }
}
