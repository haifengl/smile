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
 * How often the first draft of the multi-token predictor equals the token the main model generates. For every case of the
 * oracle: greedy-generate, run the sequence through the main model once (streams and logits of every row), through the
 * predictor once (token {@code i + 1} with the stream of row {@code i}), compare the predictor's argmax with the main model's
 * argmax two positions ahead. Usage: {@code Qwen4MtpCheck <checkpoint> <oracle dir> <tokens> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4MtpCheck {
    static int argmax(float[] a, int off, int n) {
        int best = 0;
        for (int i = 1; i < n; i++) {
            if (a[off + i] > a[off + best]) {
                best = i;
            }
        }
        return best;
    }

    public static void main(String[] args) throws Exception {
        JsonNode all = new ObjectMapper().readTree(Path.of(args[1], "oracle_full.json").toFile());
        int gen = Integer.parseInt(args[2]);
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[3]))) {
            Qwen4Mtp mtp = new Qwen4Mtp(model.checkpoint(), model.modelArgs(), model.embedTable(), model.head());
            int vocab = model.modelArgs().vocabSize();
            int hits = 0, total = 0, mainHits = 0;
            for (String name : new String[]{"english", "code", "chinese", "math", "multiturn", "system"}) {
                JsonNode c = all.get(name);
                int[] prompt = new int[c.get("ids").size()];
                for (int i = 0; i < prompt.length; i++) {
                    prompt[i] = c.get("ids").get(i).asInt();
                }
                int[] seq = java.util.Arrays.copyOf(prompt, prompt.length + gen);
                Qwen4Model.Session s = model.newSession(seq.length + 16);
                float[] lg = model.forward(s, prompt).to(Device.CPU()).floatArray();
                for (int g = 0; g < gen; g++) {
                    int next = argmax(lg, 0, vocab);
                    seq[prompt.length + g] = next;
                    lg = model.forward(s, new int[]{next}).to(Device.CPU()).floatArray();
                }
                s.close();
                Tensor[] stream = new Tensor[1];
                model.tap = (n, t) -> {
                    if (n.equals("stream")) {
                        stream[0] = smile.torch.Aten.one("aten::clone", t);
                        stream[0].detachFromScopes();
                    }
                };
                Qwen4Model.Session s2 = model.newSession(seq.length + 16);
                float[] mainLogits = model.forward(s2, seq, true).to(Device.CPU()).floatArray();
                model.tap = null;
                int t = seq.length;
                Tensor rows = smile.torch.Aten.one("aten::narrow", stream[0], 0L, 0L, (long) t - 1);
                Qwen4Attention.State st = mtp.newState(t + 16);
                int[] next = java.util.Arrays.copyOfRange(seq, 1, t);
                Tensor[] out = mtp.forward(next, rows, st, 0);
                float[] ml = out[0].to(Device.CPU()).floatArray();
                int h = 0, n = 0, mh = 0;
                for (int i = prompt.length - 1; i + 2 < t; i++) {
                    int d = argmax(ml, i * vocab, vocab);
                    int target = seq[i + 2];
                    h += d == target ? 1 : 0;
                    mh += argmax(mainLogits, (i + 1) * vocab, vocab) == target ? 1 : 0;
                    n++;
                }
                System.out.printf("%-10s first draft equals the next-next token in %d of %d positions (main teacher-forced: %d)%n",
                        name, h, n, mh);
                hits += h;
                total += n;
                mainHits += mh;
                s2.close();
            }
            System.out.printf("overall: %.3f (main model on the same text: %.3f)%n", hits / (double) total, mainHits / (double) total);
        }
        Runtime.getRuntime().halt(0);
    }
}
