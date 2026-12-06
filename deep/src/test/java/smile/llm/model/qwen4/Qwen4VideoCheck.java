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
import smile.llm.VideoUrlPart;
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
 * A clip (a directory of frames) through the processor and the engine. Prints the prompt ids as the reference processor made
 * them (compare with {@code hf_video.json}) and the model's answers. Usage:
 * {@code Qwen4VideoCheck <checkpoint> <device> <frames dir> <hf_video.json> <question>}.
 *
 * @author Haifeng Li
 */
public class Qwen4VideoCheck {
    public static void main(String[] args) throws Exception {
        Qwen4 m = Qwen4.build(args[0], 0, 16384, Byte.parseByte(args[1]));
        var mm = m.processMultimodal(new Message[]{new Message(Role.user, List.of(new VideoUrlPart(args[2], null),
                new TextPart("What happens in the video?")))}, null);
        int[] ids = mm.inputIds();
        JsonNode hf = new ObjectMapper().readTree(Path.of(args[3]).toFile());
        JsonNode want = hf.get("input_ids");
        // the reference ids were made for the plain prompt of the 'What happens' question
        boolean same = want.size() == ids.length;
        int firstDiff = -1;
        for (int i = 0; same && i < ids.length; i++) {
            if (want.get(i).asInt() != ids[i]) {
                same = false;
                firstDiff = i;
            }
        }
        System.out.printf("prompt ids: %d (reference %d), identical: %s%s%n", ids.length, want.size(), same,
                firstDiff >= 0 ? " first difference at " + firstDiff : "");
        float[] px = mm.images.get(0).pixels().to(smile.deep.tensor.ScalarType.Float).to(smile.deep.tensor.Device.CPU()).floatArray();
        double mean = 0, sq = 0;
        for (float v : px) {
            mean += v;
            sq += v * (double) v;
        }
        mean /= px.length;
        System.out.printf("pixels %d values, mean %.5f std %.5f first %.4f %.4f %.4f; grid %s%n", px.length, mean,
                Math.sqrt(sq / px.length - mean * mean), px[0], px[1], px[2], java.util.Arrays.toString(mm.images.get(0).grid()));
        InferenceEngine engine = new InferenceEngine(m, 2, 2, 2048, 120_000, 0);
        for (String q : new String[]{"What color is the square at the start of the video, and at the end? Answer briefly.",
                "Describe what moves in the video in one sentence."}) {
            var p = m.processMultimodal(new Message[]{new Message(Role.user, List.of(new VideoUrlPart(args[2], null), new TextPart(q)))}, null);
            ChatCompletion c = engine.submit(GenerationRequest.ofMultimodal(p, 800, 0.0, 1.0, false, 0, null, null, false, 7))
                    .future().get(600, TimeUnit.SECONDS);
            String text = c.content();
            int close = text.lastIndexOf("</think>");
            System.out.println("Q: " + q + "\nA: " + text.substring(close < 0 ? 0 : close + 8).strip().replace("\n", " "));
        }
        Runtime.getRuntime().halt(0);
    }
}
