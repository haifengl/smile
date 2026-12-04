/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.inkling;

import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.engine.Sampling;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A request whose draft context outgrows the draft budget loses its draft but not its life: speculation stops with an
 * {@link UnsupportedOperationException} (which the engine answers with plain decoding) and plain decoding goes on.
 *
 * <p>Opt-in, GPU: {@code INKLING_CKPT}, {@code INKLING_DEVICE}; run with {@code -Dsmile.inkling.draft.budget.mb=26} (the fixed
 * 8.5 MB of the two sliding rings plus 4096 positions of the global layer, the context a short prompt starts with, so it cannot
 * grow to 8192).
 *
 * @author Haifeng Li
 */
public class InklingDraftBudgetGpuTest {
    @Test
    public void testGivenSmallBudgetThenSpeculationStopsAndPlainDecodingContinues() throws Exception {
        String ckpt = System.getenv("INKLING_CKPT");
        Assumptions.assumeTrue(ckpt != null && Long.getLong("smile.inkling.draft.budget.mb", 0L) > 0, "set INKLING_CKPT and the budget");
        byte device = Byte.parseByte(System.getenv().getOrDefault("INKLING_DEVICE", "0"));
        try (Inkling model = Inkling.build(ckpt, 0, 8192, device)) {
            assertTrue(model.hasDraft(), "no draft");
            String text = "The quick brown fox jumps over the lazy dog near the river bank. ".repeat(30) + "Continue the story at length.";
            int[] prompt = model.encodeChat(new Message[]{new Message(Role.user, List.of(new TextPart(text)))}, ChatOptions.NONE);
            int id = model.bind(prompt, prompt.length + 6000);
            int last;
            try (Tensor logits = model.prefill(id, prompt, 0)) {
                last = Sampling.sampleTokenIds(logits, 0.0, 1.0)[0];
            }
            int produced = 1;
            boolean dropped = false;
            while (produced < 5500 && !dropped) {
                try {
                    int[][] got = model.speculateStep(new int[]{id}, new int[]{last}, new int[]{prompt.length + produced - 1}, 7, 0.0, 1.0);
                    for (int t : got[0]) {
                        last = t;
                        produced++;
                    }
                } catch (UnsupportedOperationException e) {
                    dropped = true;
                    System.out.println("draft dropped after " + produced + " tokens: " + e.getMessage());
                }
            }
            assertTrue(dropped, "the draft was never dropped although its context cannot fit the budget");
            for (int i = 0; i < 20; i++) {
                try (Tensor lg = model.decodeStep(new int[]{id}, new int[]{last}, new int[]{prompt.length + produced - 1})) {
                    last = Sampling.sampleTokenIds(lg, 0.0, 1.0)[0];
                    produced++;
                }
            }
            final int lastToken = last, at = prompt.length + produced - 1;
            assertThrows(UnsupportedOperationException.class,
                    () -> model.speculateStep(new int[]{id}, new int[]{lastToken}, new int[]{at}, 7, 0.0, 1.0));
            model.evict(id);
        }
    }
}
