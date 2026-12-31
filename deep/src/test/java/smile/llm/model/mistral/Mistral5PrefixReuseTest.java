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
import java.util.Arrays;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.Message;
import smile.llm.Role;
import smile.torch.Aten;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A request that starts with an earlier request's prompt goes on from that one's snapshot, with the logits of a cold
 * start, and can be speculated. Opt-in: set {@code MISTRAL5_PREFIX} to the number of ranks; {@code MISTRAL5_DIR} is
 * the checkpoint.
 */
public class Mistral5PrefixReuseTest {
    private static double rel(Tensor got, Tensor want) {
        Tensor a = got.to(ScalarType.Float);
        Tensor b = want.to(ScalarType.Float);
        double num = Aten.one("aten::linalg_vector_norm", Aten.one("aten::sub.Tensor", a, b), 2.0).doubleValue();
        return num / Aten.one("aten::linalg_vector_norm", b, 2.0).doubleValue();
    }

    private static int argmax(Tensor logits) {
        return Aten.one("aten::argmax", logits, -1L).intValue();
    }

    @Test
    public void testGivenASharedPrefixThenTheRequestGoesOnFromTheSnapshot() throws Exception {
        String env = System.getenv("MISTRAL5_PREFIX");
        Assumptions.assumeTrue(env != null, "set MISTRAL5_PREFIX");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        byte[] devices = new byte[Integer.parseInt(env)];
        for (int i = 0; i < devices.length; i++) {
            devices[i] = (byte) i;
        }
        try (Mistral5 model = Mistral5.build(dir.toString(), 0, 16384, devices, 3, true)) {
            var text = new StringBuilder();
            for (int i = 0; i < 300; i++) {
                text.append("Record ").append(i).append(" says ").append(i * 37 % 1000).append(". ");
            }
            int[] first = model.encodeChat(new Message(Role.user, text + "What does record 17 say?"));
            int[] second = model.encodeChat(new Message(Role.user, text + "What does record 23 say? Number only."));

            // cold, with reuse off
            model.setPrefixReuseEnabled(false);
            int id = model.bind(second, second.length + 64);
            assertEquals(0, model.prefixLen(id));
            Tensor cold = model.prefill(id, second, 0);
            model.evict(id);
            model.setPrefixReuseEnabled(true);

            // an earlier request leaves a snapshot; an unrelated one in between must not take its session
            run(model, first, 30);
            run(model, model.encodeChat(new Message(Role.user, "Name three colours.")), 10);

            id = model.bind(second, second.length + 64);
            int matched = model.prefixLen(id);
            System.out.printf("prefix reuse: %d of %d tokens%n", matched, second.length);
            assertEquals(first.length - 32, matched, "the snapshot of the first prompt is not reused");
            long start = System.nanoTime();
            Tensor warm = model.prefill(id, second, matched);
            System.out.printf("warm prefill %.0f ms, logits relL2 %.2e, argmax %d and %d%n",
                    (System.nanoTime() - start) / 1e6, rel(warm, cold), argmax(warm), argmax(cold));
            assertTrue(rel(warm, cold) < 0.05, "warm logits differ from cold ones");
            assertEquals(argmax(cold), argmax(warm));

            // speculation goes on from the restored draft cache
            int token = argmax(warm);
            var reply = new java.util.ArrayList<Integer>();
            reply.add(token);
            int position = second.length;
            int rounds = 0;
            while (reply.size() < 24 && Arrays.stream(model.stopTokens()).noneMatch(reply::contains)) {
                for (int next : model.speculateStep(new int[]{id}, new int[]{token}, new int[]{position}, 3, 0, 1)[0]) {
                    reply.add(next);
                    token = next;
                    position++;
                }
                rounds++;
            }
            String said = model.decode(reply.stream().mapToInt(Integer::intValue).toArray());
            System.out.printf("%d tokens in %d rounds, reply: %s%n", reply.size(), rounds, said.replace('\n', ' '));
            assertTrue(said.contains(String.valueOf(23 * 37 % 1000)), said);
            model.evict(id);

            // cold, but cut where the warm run resumed: the same forwards, so any difference is a wrong state
            model.setPrefixReuseEnabled(false);
            id = model.bind(second, second.length + 64);
            model.prefillChunk(id, second, 0, matched);
            Tensor cut = model.prefill(id, second, matched);
            System.out.printf("warm against a cold run cut at %d: relL2 %.2e; cut against one run: %.2e%n",
                    matched, rel(warm, cut), rel(cut, cold));
            assertTrue(rel(warm, cut) < 1e-3, "the restored state differs from a computed one");
            model.evict(id);
        }
    }

    private static void run(Mistral5 model, int[] prompt, int tokens) {
        int id = model.bind(prompt, prompt.length + tokens + 4);
        try (Tensor logits = model.prefill(id, prompt, model.prefixLen(id))) {
            int token = argmax(logits);
            for (int i = 0; i < tokens; i++) {
                try (Tensor next = model.decodeStep(new int[]{id}, new int[]{token}, new int[]{prompt.length + i})) {
                    token = argmax(next);
                }
            }
        } finally {
            model.evict(id);
        }
    }
}
