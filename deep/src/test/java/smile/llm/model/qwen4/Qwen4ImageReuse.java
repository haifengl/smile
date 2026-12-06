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
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import smile.llm.ChatCompletion;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.engine.GenerationRequest;
import smile.llm.engine.InferenceEngine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Prefix reuse for image prompts: the same long image prompt twice (the second resumes from a snapshot: same answer, shorter
 * time), then two different images behind the same text (no false hit). Usage:
 * {@code Qwen4ImageReuse <checkpoint> <device> <image a> <image b>}.
 *
 * @author Haifeng Li
 */
public class Qwen4ImageReuse {
    static String run(Qwen4 m, InferenceEngine engine, String image, String question) throws Exception {
        var mm = m.processMultimodal(new Message[]{new Message(Role.user, List.of(new ImageUrlPart(image),
                new TextPart(question)))}, null);
        long t0 = System.nanoTime();
        ChatCompletion c = engine.submit(GenerationRequest.ofMultimodal(mm, 2, 0.0, 1.0, false, 0, null, null, false, 7))
                .future().get(600, TimeUnit.SECONDS);
        System.out.printf("  %d prompt tokens, %.2f s%n", mm.inputIds().length, (System.nanoTime() - t0) / 1e9);
        return c.content();
    }

    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 16384, Byte.parseByte(args[1]));
        InferenceEngine engine = new InferenceEngine(m, 4, 4, 2048, 120_000, 0);
        String filler = "Consider the picture carefully. ".repeat(300);
        String q = filler + "What is the dominant color? Answer with one word.";
        System.out.println("A first:");
        String a1 = run(m, engine, args[2], q);
        System.out.println("A again:");
        String a2 = run(m, engine, args[2], q);
        System.out.println("B (other image, same text):");
        String b1 = run(m, engine, args[3], q);
        System.out.println("B again:");
        String b2 = run(m, engine, args[3], q);
        System.out.println("A same answer twice: " + a1.equals(a2) + "; B same twice: " + b1.equals(b2));
        System.out.println("A: " + a1.replace("\n", " ").substring(Math.max(0, a1.length() - 60)));
        System.out.println("B: " + b1.replace("\n", " ").substring(Math.max(0, b1.length() - 60)));
        Runtime.getRuntime().halt(0);
    }
}
