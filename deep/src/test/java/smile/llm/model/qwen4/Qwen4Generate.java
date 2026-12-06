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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Greedy generation of {@link Qwen4Model} from a prompt of the oracle file, compared with the text vLLM produced.
 * Usage: {@code Qwen4Generate <checkpoint> <oracle dir> <case> <layers> <device> <tokens>}.
 *
 * @author Haifeng Li
 */
public class Qwen4Generate {
    public static void main(String[] args) throws Exception {
        String dir = args[0];
        JsonNode root = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile());
        JsonNode c = root.get(args[2]);
        int[] ids = new int[c.get("ids").size()];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.get("ids").get(i).asInt();
        }
        int steps = Integer.parseInt(args[5]);
        Qwen4Tokenizer tokenizer = Qwen4Tokenizer.of(dir);
        try (Qwen4Model model = Qwen4Model.load(dir, Integer.parseInt(args[3]), Byte.parseByte(args[4]))) {
            Qwen4Model.Session s = model.newSession(args.length > 6 ? Integer.parseInt(args[6]) : ids.length + steps + 8);
            long t0 = System.nanoTime();
            var logits = model.forward(s, ids);
            double prefill = (System.nanoTime() - t0) / 1e9;
            StringBuilder out = new StringBuilder();
            int[] gen = new int[steps];
            t0 = System.nanoTime();
            for (int i = 0; i < steps; i++) {
                float[] lg = logits.to(Device.CPU()).floatArray();
                int best = 0;
                for (int j = 1; j < lg.length; j++) {
                    if (lg[j] > lg[best]) {
                        best = j;
                    }
                }
                gen[i] = best;
                logits = model.forward(s, new int[]{best});
            }
            double decode = (System.nanoTime() - t0) / 1e9;
            String mine = tokenizer.decode(gen);
            String theirs = c.get("completion").asString();
            int common = 0;
            while (common < Math.min(mine.length(), theirs.length()) && mine.charAt(common) == theirs.charAt(common)) {
                common++;
            }
            System.out.printf("prefill %.2f s, %d decode steps %.2f s (%.1f ms/token)%n", prefill, steps, decode, 1000 * decode / steps);
            System.out.println("profile (prefill + decode eager steps): " + Qwen4Model.profile());
            System.out.println("mine  : " + mine.replace("\n", "\\n"));
            System.out.println("oracle: " + theirs.replace("\n", "\\n"));
            System.out.println("common prefix of " + common + " characters");
        }
        Runtime.getRuntime().halt(0);
    }
}
