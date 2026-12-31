/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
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
package smile.llm.model.mistral;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.llm.ChatOptions;
import smile.llm.Message;
import smile.llm.Role;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Greedy chat on the real model over all GPUs: a fact, arithmetic, code, and a needle in a prompt longer than the
 * sparse layers' top-k. Opt-in: {@code MISTRAL5_CHAT=<gpus>}.
 */
public class Mistral5ChatTest {
    @Test
    public void testGivenQuestionsThenModelAnswers() throws Exception {
        int gpus = Integer.parseInt(System.getenv().getOrDefault("MISTRAL5_CHAT", "0"));
        Assumptions.assumeTrue(gpus > 0, "set MISTRAL5_CHAT");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        byte[] devices = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            devices[i] = (byte) i;
        }
        String document = Files.readString(dir.resolve("LICENSE.md"));
        String needle = Files.readString(dir.resolve("README.md")).substring(0, 6000)
                + "\n\nThe secret code word is 'heliotrope'.\n\n" + document
                + "\n\nWhat is the secret code word mentioned above?";
        String[][] cases = {
                {"What is the capital of France? Answer in one word.", "Paris"},
                {"What is 17 * 23? Answer with the number only.", "391"},
                {"Write a Python function fib(n) returning the n-th Fibonacci number.", "def fib"},
                {needle, "heliotrope"},
        };
        try (Mistral5 model = Mistral5.build(dir.toString(), 0, 16384, devices, 4, false)) {
            for (String[] c : cases) {
                int[] prompt = model.encodeChat(new Message[]{new Message(Role.user, c[0])},
                        new ChatOptions(null, null, false, null, "low", null));
                long start = System.nanoTime();
                var reply = model.generate(prompt, 400, 0.0, 1.0, false, 0, null, null);
                System.out.printf("prompt %d tokens, reply %d tokens in %.0f s (%s): %s%n", prompt.length,
                        reply.completionTokens().length, (System.nanoTime() - start) / 1e9, reply.reason(), reply.content());
                assertTrue(reply.content().contains(c[1]), "no '" + c[1] + "' in " + reply.content());
            }
        }
    }

    /**
     * Threads that generate at the same time share the ranks. Their work has to reach every rank in the same order:
     * ranks that disagree wait for each other in different collectives for ever. Opt-in like the test above.
     */
    @Test
    public void testGivenConcurrentCallersThenEveryRequestIsAnswered() throws Exception {
        int gpus = Integer.parseInt(System.getenv().getOrDefault("MISTRAL5_CHAT", "0"));
        Assumptions.assumeTrue(gpus > 0, "set MISTRAL5_CHAT");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        byte[] devices = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            devices[i] = (byte) i;
        }
        int callers = 4;
        var pool = Executors.newFixedThreadPool(callers);
        try (Mistral5 model = Mistral5.build(dir.toString(), 0, 4096, devices, callers, false)) {
            var replies = new ArrayList<Future<String>>();
            for (int i = 0; i < 3 * callers; i++) {
                int a = 100 + 37 * i;
                int[] prompt = encode(model, "What is " + a + " + 1000? Answer with the number only.");
                replies.add(pool.submit(() -> model.generate(prompt, 200, 0.0, 1.0, false, 0, null, null).content()));
            }
            for (int i = 0; i < replies.size(); i++) {
                String expected = String.valueOf(1100 + 37 * i);
                String reply = replies.get(i).get(5, TimeUnit.MINUTES);
                assertTrue(reply.replace(",", "").contains(expected), "no '" + expected + "' in " + reply);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * A fact hidden a tenth of the way into a long list of look-alike records, at each prompt size of
     * {@code MISTRAL5_NEEDLE} (tokens, comma separated). Opt-in.
     */
    @Test
    public void testGivenLongPromptThenNeedleIsFound() throws Exception {
        String sizes = System.getenv("MISTRAL5_NEEDLE");
        Assumptions.assumeTrue(sizes != null, "set MISTRAL5_NEEDLE");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        byte[] devices = {0, 1, 2, 3, 4, 5, 6, 7};
        try (Mistral5 model = Mistral5.build(dir.toString(), 0, 0, devices, 1, false)) {
            for (String size : sizes.split(",")) {
                int target = Integer.parseInt(size.trim());
                int[] prompt = needlePrompt(model, target, 2000);
                long start = System.nanoTime();
                var reply = model.generate(prompt, 200, 0.0, 1.0, false, 0, null, null);
                System.out.printf("needle: prompt %d tokens, reply %d tokens in %.0f s: %s%n", prompt.length,
                        reply.completionTokens().length, (System.nanoTime() - start) / 1e9, reply.content());
                assertTrue(reply.content().contains("4817"), reply.content());
            }
        }
    }

    /** About {@code target} tokens of records, one of them the needle, and the question. */
    private static int[] needlePrompt(Mistral5 model, int target, int sample) {
        int perRecord = encode(model, records(sample)).length / sample;
        return encode(model, records(Math.max(20, target / Math.max(1, perRecord))));
    }

    private static String records(int count) {
        var text = new StringBuilder("Read these records, then answer the question at the end.\n\n");
        for (int i = 0; i < count; i++) {
            if (i == count / 10) {
                text.append("Record X: the vault under the lighthouse opens with the number 4817.\n");
            }
            text.append("Record ").append(i).append(": the warehouse in sector ").append(i % 97).append(" holds ")
                    .append(i * 7 % 1000).append(" crates.\n");
        }
        return text.append("\nWhich number opens the vault under the lighthouse? Answer with the number only.").toString();
    }

    private static int[] encode(Mistral5 model, String content) {
        return model.encodeChat(new Message[]{new Message(Role.user, content)},
                new ChatOptions(null, null, false, null, "low", null));
    }
}
