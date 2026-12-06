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
 * Images through the engine: every {@code step}-th item of the generated image benchmark ({@code items.json} of
 * {@code deepseek/image_bench_gen.py}). Usage: {@code Qwen4ImageCheck <checkpoint> <device> <images dir> <step>}.
 *
 * @author Haifeng Li
 */
public class Qwen4ImageCheck {
    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 16384, Byte.parseByte(args[1]));
        InferenceEngine engine = new InferenceEngine(m, 4, 4, 2048, 120_000, 0);
        JsonNode items = new ObjectMapper().readTree(Path.of(args[2], "items.json").toFile());
        int step = Integer.parseInt(args[3]);
        List<JsonNode> picked = new ArrayList<>();
        for (int i = 0; i < items.size(); i += step) {
            picked.add(items.get(i));
        }
        List<java.util.concurrent.CompletableFuture<ChatCompletion>> futures = new ArrayList<>();
        long t0 = System.nanoTime();
        for (JsonNode it : picked) {
            String file = Path.of(args[2], it.get("file").asString().replaceFirst("^/t/", "")).toString();
            var mm = m.processMultimodal(new Message[]{new Message(Role.user, List.of(new ImageUrlPart(file),
                    new TextPart(it.get("q").asString())))}, null);
            futures.add(engine.submit(GenerationRequest.ofMultimodal(mm, 1500, 0.0, 1.0, false, 0, null, null, false, 7)).future());
        }
        int ok = 0;
        for (int i = 0; i < picked.size(); i++) {
            ChatCompletion c = futures.get(i).get(900, TimeUnit.SECONDS);
            String text = c.content();
            int close = text.lastIndexOf("</think>");
            String answer = text.substring(close < 0 ? 0 : close + 8).strip();
            String want = picked.get(i).get("a").asString();
            boolean good = answer.toLowerCase().replace("*", "").contains(want.toLowerCase());
            ok += good ? 1 : 0;
            System.out.printf("%-10s expected %-8s got %-30s %s%n", picked.get(i).get("kind").asString(), want,
                    answer.replace("\n", " ").substring(0, Math.min(30, answer.length())), good ? "ok" : "WRONG");
        }
        System.out.printf("%d / %d correct in %.1f s%n", ok, picked.size(), (System.nanoTime() - t0) / 1e9);
        Runtime.getRuntime().halt(0);
    }
}
