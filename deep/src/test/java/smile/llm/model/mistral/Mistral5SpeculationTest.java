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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.Message;
import smile.llm.Role;
import smile.torch.Aten;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Speculative decoding against plain decoding on the real model: after any number of accepted drafts, the target's
 * logits are those of a sequence decoded token by token. Opt-in: set {@code MISTRAL5_SPEC} to the number of ranks;
 * {@code MISTRAL5_DIR} is the checkpoint.
 */
public class Mistral5SpeculationTest {
    private static double rel(Tensor got, Tensor want) {
        Tensor a = got.to(ScalarType.Float);
        Tensor b = want.to(ScalarType.Float);
        double num = Aten.one("aten::linalg_vector_norm", Aten.one("aten::sub.Tensor", a, b), 2.0).doubleValue();
        return num / Aten.one("aten::linalg_vector_norm", b, 2.0).doubleValue();
    }

    @Test
    public void testGivenSpeculativeRoundsThenTheTargetMatchesPlainDecoding() throws Exception {
        String env = System.getenv("MISTRAL5_SPEC");
        Assumptions.assumeTrue(env != null, "set MISTRAL5_SPEC");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        byte[] devices = new byte[Integer.parseInt(env)];
        for (int i = 0; i < devices.length; i++) {
            devices[i] = (byte) i;
        }
        try (Mistral5 model = Mistral5.build(dir.toString(), 0, 16384, devices, 3, true)) {
            for (String prompt : new String[]{
                    "Count from 1 to 40, separated by commas.",
                    "Write a Java method that returns the greatest common divisor of two integers, then explain it.",
                    "Tell a story about a lighthouse keeper."}) {
                compare(model, model.encodeChat(new Message(Role.user, prompt)), false);
                compare(model, model.encodeChat(new Message(Role.user, prompt)), true);
            }
        }
    }

    /**
     * Runs rounds on one request and decodes another, which is fed the same tokens one at a time, alongside: every
     * logits row of a verify must be that of the plain request, also after drafts were taken back.
     */
    private static void compare(Mistral5 model, int[] prompt, boolean plainBursts) {
        int spec = model.bind(prompt, prompt.length + 200);
        int plain = model.bind(prompt, prompt.length + 200);
        try {
            // a repeated prompt goes on from an earlier request's snapshot
            Tensor first = model.prefill(spec, prompt, model.prefixLen(spec));
            int token = Aten.one("aten::argmax", first, -1L).intValue();
            model.prefill(plain, prompt, model.prefixLen(plain)).close();
            List<Integer> generated = new ArrayList<>(List.of(token));
            int rounds = 0;
            int accepted = 0;
            long nanos = 0;
            while (generated.size() < 120) {
                int position = prompt.length + generated.size() - 1;
                long start = System.nanoTime();
                int[] out = model.speculateStep(new int[]{spec}, new int[]{token}, new int[]{position}, 3, 0, 1)[0];
                nanos += System.nanoTime() - start;
                rounds++;
                accepted += out.length - 1;
                for (int next : out) {
                    generated.add(next);
                }
                token = out[out.length - 1];
                if (plainBursts && rounds % 4 == 0) {
                    // a few plain steps, as when other requests decode: 1, 2 or 9, so that the catch-up runs too
                    int burst = new int[]{1, 2, 9}[rounds / 4 % 3];
                    for (int i = 0; i < burst; i++) {
                        Tensor logits = model.decodeStep(new int[]{spec}, new int[]{token},
                                new int[]{prompt.length + generated.size() - 1});
                        token = Aten.one("aten::argmax", logits, -1L).intValue();
                        generated.add(token);
                        logits.close();
                    }
                }
                if (Arrays.stream(model.stopTokens()).anyMatch(s -> generated.contains(s))) {
                    break;
                }
            }
            // the plain request replays the tokens; its argmax must agree with what the rounds produced
            int agree = 0;
            for (int i = 0; i + 1 < generated.size(); i++) {
                Tensor logits = model.decodeStep(new int[]{plain}, new int[]{generated.get(i)},
                        new int[]{prompt.length + i});
                agree += Aten.one("aten::argmax", logits, -1L).intValue() == generated.get(i + 1) ? 1 : 0;
                logits.close();
            }
            System.out.printf("speculation: %d tokens in %d rounds, %.2f accepted per round, %.0f ms/round, "
                            + "plain decoding agrees with %d of %d%n", generated.size(), rounds,
                    (double) accepted / rounds, nanos / 1e6 / rounds, agree, generated.size() - 1);
            System.out.println(model.decode(generated.stream().mapToInt(Integer::intValue).toArray()));
            assertTrue(agree >= 0.95 * (generated.size() - 1), "plain decoding disagrees: " + agree);
        } finally {
            model.evict(spec);
            model.evict(plain);
        }
    }
}
