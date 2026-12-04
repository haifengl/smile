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

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A draft sharded over the ranks of the target (heads and FFN columns split, an all-reduce after the attention and FFN
 * outputs of every draft layer) against the same draft on one GPU: both absorb the same random target features and draft
 * from the same anchors. The sharded sums are rounded to bf16 at different places, so a block may differ in a token now and
 * then; most tokens must be identical, the context bytes per rank must be an eighth, and a restored snapshot must draft
 * like the context it came from.
 *
 * <p>Opt-in, needs the GPUs of the target: {@code INKLING_CKPT}, {@code INKLING_TP} (e.g. {@code 0,1,2,3,4,5,6,7}).
 *
 * @author Haifeng Li
 */
public class InklingDraftShardGpuTest {
    @Test
    public void testGivenSameFeaturesThenShardedAndSingleDraftsAgree() throws Exception {
        String ckpt = System.getenv("INKLING_CKPT");
        String tp = System.getenv("INKLING_TP");
        Assumptions.assumeTrue(ckpt != null && tp != null, "set INKLING_CKPT and INKLING_TP");
        String[] ids = tp.split(",");
        byte[] devices = new byte[ids.length];
        for (int i = 0; i < devices.length; i++) {
            devices[i] = Byte.parseByte(ids[i].trim());
        }
        InklingModelArgs args = InklingModelArgs.fromCheckpoint(ckpt, 8192);
        InklingRanks ranks = InklingRanks.load(ckpt, args, devices);
        try {
            InklingDraft[] slices = ranks.onRanks(r -> {
                try {
                    return InklingDraft.load(ckpt, ranks.model(r), Device.CUDA(devices[r]), ranks.model(r).shard);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }).toArray(new InklingDraft[0]);
            InklingDraft sharded = InklingDraft.join(slices, ranks);
            InklingDraft single = ranks.onRank(0, () -> {
                try {
                    return InklingDraft.load(ckpt, ranks.model(0), Device.CUDA(devices[0]));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertTrue(sharded.sharded());
            int capacity = 6000;
            assertEquals(single.contextBytes(capacity), sharded.contextBytes(capacity) * devices.length, "context bytes per rank");
            InklingDraft.State a = ranks.onRank(0, () -> single.newState(capacity));
            InklingDraft.State b = sharded.newState(capacity);
            InklingDraft.State c = sharded.newState(capacity);
            Random random = new Random(11);
            int taps = single.taps().length, hidden = single.hidden(), vocab = args.unpaddedVocabSize();
            int pos = 0;
            InklingDraft.Snapshot snap = null;
            float[] lastChunk = null;
            int lastAt = 0;
            for (int n : new int[]{3000, 1200, 300}) {
                float[] data = new float[n * taps * hidden];
                for (int i = 0; i < data.length; i++) {
                    data[i] = (float) random.nextGaussian();
                }
                final int at = pos;
                if (n == 300) {
                    snap = sharded.snapshot(b, at);                       // taken before the last chunk is absorbed
                    lastChunk = data;
                    lastAt = at;
                }
                ranks.onRank(0, () -> {
                    try (var guard = Tensor.noGradGuard()) {
                        single.absorb(a, Ix.bf16(Tensor.of(data, n, taps, hidden).to(Device.CUDA(devices[0]))), at);
                    }
                    return null;
                });
                ranks.onRanks(r -> {
                    try (var guard = Tensor.noGradGuard()) {
                        Tensor f = Ix.bf16(Tensor.of(data, n, taps, hidden).to(Device.CUDA(devices[r])));
                        slices[r].absorb(InklingDraft.part(b, r), f, at);
                        slices[r].absorb(InklingDraft.part(c, r), f, at);
                    }
                    return null;
                });
                pos += n;
            }
            final int end = pos;
            int agree = 0, same = 0, total = 0, trials = 30;
            for (int t = 0; t < trials; t++) {
                int anchor = random.nextInt(vocab);
                int[] one = ranks.onRank(0, () -> {
                    try (var guard = Tensor.noGradGuard()) {
                        return Ix.scopedTask(() -> single.draft(a, anchor, end));
                    }
                });
                int[] many = sharded.draft(b, anchor, end);
                agree += Arrays.equals(one, many) ? 1 : 0;
                for (int i = 0; i < one.length; i++) {
                    same += one[i] == many[i] ? 1 : 0;
                    total++;
                }
            }
            System.out.println("sharded vs single draft: " + agree + " of " + trials + " blocks and " + same + " of " + total + " tokens identical");
            // random features give flat logits, where a bf16 rounding difference flips the argmax: judge by tokens (a wrong slice would agree on almost none)
            assertTrue(same >= total * 0.6, "sharded and single drafts agreed on only " + same + " of " + total + " tokens");
            InklingDraft.State fresh = sharded.newState(capacity);
            sharded.restore(fresh, snap);
            final float[] chunk = lastChunk;
            final int chunkAt = lastAt;
            ranks.onRanks(r -> {
                try (var guard = Tensor.noGradGuard()) {
                    slices[r].absorb(InklingDraft.part(fresh, r), Ix.bf16(Tensor.of(chunk, 300, taps, hidden).to(Device.CUDA(devices[r]))), chunkAt);
                }
                return null;
            });
            for (int t = 0; t < 5; t++) {
                int anchor = random.nextInt(vocab);
                assertArrayEquals(sharded.draft(c, anchor, end), sharded.draft(fresh, anchor, end), "restored context");
            }
            snap.close();
            for (InklingDraft.State s : List.of(b, c, fresh)) {
                sharded.closeState(s);
            }
            ranks.onRank(0, () -> {
                a.close();
                return null;
            });
        } finally {
            ranks.close();
        }
    }
}
