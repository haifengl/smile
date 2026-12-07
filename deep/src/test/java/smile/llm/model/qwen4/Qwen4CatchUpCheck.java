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
 * Speculation that resumes after plain steps: the predictor catches up on the steps taken without it, so the tokens per round
 * after the gap match those before it. The gap is run alone (one request) or inside a batch of two. Usage:
 * {@code Qwen4CatchUpCheck <checkpoint> <oracle dir> <device> <batch|single>}.
 *
 * @author Haifeng Li
 */
public class Qwen4CatchUpCheck {
    static int argmax(float[] a) {
        int best = 0;
        for (int i = 1; i < a.length; i++) {
            if (a[i] > a[best]) {
                best = i;
            }
        }
        return best;
    }

    public static void main(String[] args) throws Exception {
        JsonNode all = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile());
        boolean batch = args[3].equals("batch");
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[2]))) {
            double beforeSum = 0, afterSum = 0;
            int cases = 0;
            for (String name : new String[]{"english", "code", "chinese", "math"}) {
                JsonNode c = all.get(name);
                int[] prompt = new int[c.get("ids").size()];
                for (int i = 0; i < prompt.length; i++) {
                    prompt[i] = c.get("ids").get(i).asInt();
                }
                Qwen4Model.Session q = model.newSession(prompt.length + 400);
                Qwen4Model.Session other = model.newSession(prompt.length + 400);
                int last = argmax(model.forward(q, prompt).to(Device.CPU()).floatArray());
                int otherLast = argmax(model.forward(other, prompt).to(Device.CPU()).floatArray());
                int tokens = 0, rounds = 0;
                for (int r = 0; r < 25; r++) {
                    int[] got = model.speculate(q, last, 2, 0.0, 1.0);
                    tokens += got.length;
                    rounds++;
                    last = got[got.length - 1];
                }
                double before = tokens / (double) rounds;
                // the gap: 30 plain steps
                for (int step = 0; step < 30; step++) {
                    if (batch) {
                        Tensor[] rows = model.decodeBatch(new Qwen4Model.Session[]{q, other}, new int[]{last, otherLast});
                        last = argmax(rows[0].to(Device.CPU()).floatArray());
                        otherLast = argmax(rows[1].to(Device.CPU()).floatArray());
                        rows[0].close();
                        rows[1].close();
                    } else {
                        last = argmax(model.forward(q, new int[]{last}).to(Device.CPU()).floatArray());
                    }
                }
                boolean can = model.canSpeculate(q);
                tokens = 0;
                rounds = 0;
                for (int r = 0; can && r < 25; r++) {
                    int[] got = model.speculate(q, last, 2, 0.0, 1.0);
                    tokens += got.length;
                    rounds++;
                    last = got[got.length - 1];
                }
                double after = rounds == 0 ? 0 : tokens / (double) rounds;
                System.out.printf("%-8s tokens per round before the gap %.2f, after %.2f (can speculate: %s)%n", name, before, after, can);
                beforeSum += before;
                afterSum += after;
                cases++;
                q.close();
                other.close();
            }
            System.out.printf("mean tokens per round: before %.2f, after %.2f%n", beforeSum / cases, afterSum / cases);
        }
        Runtime.getRuntime().halt(0);
    }
}
