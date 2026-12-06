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
 * Speculative decoding against plain decoding: greedy text of both, tokens per round, tokens per second. Usage:
 * {@code Qwen4SpecCheck <checkpoint> <oracle dir> <tokens> <drafts> <device>}.
 *
 * @author Haifeng Li
 */
public class Qwen4SpecCheck {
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
        int gen = Integer.parseInt(args[2]);
        int k = Integer.parseInt(args[3]);
        double temperature = args.length > 5 ? Double.parseDouble(args[5]) : 0.0;
        Qwen4Tokenizer tok = Qwen4Tokenizer.of(args[0]);
        try (Qwen4Model model = Qwen4Model.load(args[0], 0, Byte.parseByte(args[4]))) {
            long plainNs = 0, specNs = 0, plainTokens = 0, specTokens = 0, rounds = 0;
            for (String name : new String[]{"english", "code", "chinese", "math", "multiturn", "system"}) {
                JsonNode c = all.get(name);
                int[] prompt = new int[c.get("ids").size()];
                for (int i = 0; i < prompt.length; i++) {
                    prompt[i] = c.get("ids").get(i).asInt();
                }
                // plain
                Qwen4Model.Session s = model.newSession(prompt.length + gen + 64);
                int y = argmax(model.forward(s, prompt).to(Device.CPU()).floatArray());
                int[] plain = new int[gen];
                plain[0] = y;
                long t0 = System.nanoTime();
                for (int i = 1; i < gen; i++) {
                    plain[i] = argmax(model.forward(s, new int[]{plain[i - 1]}).to(Device.CPU()).floatArray());
                }
                plainNs += System.nanoTime() - t0;
                plainTokens += gen - 1;
                s.close();
                // speculative
                Qwen4Model.Session q = model.newSession(prompt.length + gen + 64);
                int first = argmax(model.forward(q, prompt).to(Device.CPU()).floatArray());
                java.util.List<Integer> out = new java.util.ArrayList<>();
                out.add(first);
                int last = first;
                t0 = System.nanoTime();
                int r = 0;
                while (out.size() < gen) {
                    if (!model.canSpeculate(q)) {
                        System.out.println("  cannot speculate at " + out.size());
                        break;
                    }
                    int[] got = model.speculate(q, last, k, temperature, 0.95);
                    for (int t : got) {
                        out.add(t);
                    }
                    last = got[got.length - 1];
                    r++;
                }
                specNs += System.nanoTime() - t0;
                specTokens += out.size() - 1;
                rounds += r;
                int common = 0;
                while (common < Math.min(gen, out.size()) && out.get(common) == plain[common]) {
                    common++;
                }
                System.out.printf("%-10s %d rounds, %.2f tokens per round, first %d tokens equal to plain greedy (of %d)%n", name, r,
                        (out.size() - 1) / (double) r, common, gen);
                if (temperature > 0) {
                    System.out.println("   " + tok.decode(out.stream().mapToInt(Integer::intValue).toArray()).replace("\n", "\\n").substring(0, 160));
                }
                q.close();
            }
            System.out.printf("plain %.1f ms/token (%.1f tok/s); speculative %.1f ms/token (%.1f tok/s), %.2f tokens per round%n",
                    plainNs / 1e6 / plainTokens, plainTokens / (plainNs / 1e9), specNs / 1e6 / specTokens, specTokens / (specNs / 1e9),
                    specTokens / (double) rounds);
        }
        Runtime.getRuntime().halt(0);
    }
}
