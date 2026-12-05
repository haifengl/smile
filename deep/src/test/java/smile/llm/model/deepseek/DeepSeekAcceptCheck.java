/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.deepseek;

import java.util.ArrayList;
import java.util.List;
import smile.deep.tensor.Tensor;
import smile.llm.Message;

/**
 * Manual driver: DSpark acceptance after a one-pass prefill, a chunked prefill and a prefill resumed from a prefix snapshot.
 * {@code main(checkpoint, gpus, approxPromptTokens)}; the server-side per-request line "DSpark request ..." (mean tokens per
 * round) is the measure, printed at evict.
 */
public class DeepSeekAcceptCheck {
    private static int argmax(float[] a) {
        int b = 0;
        for (int i = 1; i < a.length; i++) {
            if (a[i] > a[b]) {
                b = i;
            }
        }
        return b;
    }

    private static final String[] TASKS = {
            "Write a detailed essay about the history of the computer, from Babbage to modern GPUs.",
            "Explain how a hash table works, with a Java example and a discussion of collisions.",
            "Write a short story about a lighthouse keeper who finds a message in a bottle."};

    public static void main(String[] args) throws Exception {
        int gpus = Integer.parseInt(args[1]);
        int approx = Integer.parseInt(args[2]);
        byte[] dev = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            dev[i] = (byte) i;
        }
        try (DeepSeek m = DeepSeek.build(args[0], 0, approx + 1024, dev)) {
            m.setPrefixReuseEnabled(true);
            String filler = "Notes on topic %d: the committee reviewed the budget, the schedule and the open risks, and agreed to meet again next week. ";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; sb.length() < approx * 4; i++) {
                sb.append(String.format(filler, i));
            }
            for (String task : TASKS) {
                int[] prompt = m.encodeChat(Message.user(sb + "\n\nIgnoring the notes above: " + task));
                String[] modes = {"one-pass", "chunked", "resumed"};
                for (String mode : modes) {
                    DeepSeek.PREFILL_CHUNK = mode.equals("one-pass") ? 1 << 20 : 2048;
                    m.setPrefixReuseEnabled(mode.equals("resumed") || mode.equals("chunked") && false);
                    int id = m.bind(prompt, prompt.length + 200);
                    int matched = m.prefixLen(id);
                    if (mode.equals("resumed") && matched == 0) {
                        // the chunked run below stored snapshots: this one is the first, so fill the cache now
                        m.evict(id);
                        id = m.bind(prompt, prompt.length + 200);
                        matched = m.prefixLen(id);
                    }
                    m.warmPrefix(id, prompt, matched);
                    Tensor logits = m.prefillChunk(id, prompt, matched, prompt.length);
                    int t = argmax(Dsv.host(logits).floatArray());
                    List<Integer> out = new ArrayList<>();
                    int pos = prompt.length;
                    int[][] r;
                    int rounds = 0, produced = 0;
                    while (out.size() < 160) {
                        out.add(t);
                        r = m.speculateStep(new int[]{id}, new int[]{t}, new int[]{pos}, m.draftBlock(), 0.0, 1.0);
                        int[] toks = r[0];
                        rounds++;
                        produced += toks.length;
                        for (int k = 0; k + 1 < toks.length; k++) {
                            out.add(toks[k]);
                        }
                        t = toks[toks.length - 1];
                        pos += toks.length;
                    }
                    System.out.println("ACCEPT " + mode + " (prompt " + prompt.length + ", resumed at " + matched + ") " + rounds + " rounds, mean " + String.format("%.2f", (double) produced / rounds) + " tokens per round; text: "
                            + m.decode(out.stream().limit(25).mapToInt(Integer::intValue).toArray()).replace("\n", " "));
                    m.evict(id);
                    if (mode.equals("chunked")) {
                        // store snapshots for the resumed run: prefill once with reuse on
                        m.setPrefixReuseEnabled(true);
                        int w = m.bind(prompt, prompt.length + 8);
                        m.prefillChunk(w, prompt, 0, prompt.length).close();
                        m.evict(w);
                    }
                }
            }
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }
}
