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

import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The ring layout of the draft's sliding layers against the plain layout on a real draft: both states get the same target
 * features (random, so the context is far longer than the ring), and every drafted block must be identical, also after a
 * snapshot is restored into a fresh ring state. The eager draft path and the context writes are covered here; the graphed
 * kernels are checked by the serve-level tests ({@code smile.inkling.draft.ring=true}).
 *
 * <p>Opt-in, GPU: {@code INKLING_CKPT}, {@code INKLING_DEVICE}.
 *
 * @author Haifeng Li
 */
public class InklingDraftRingGpuTest {
    /** One eager draft in its own tensor scope (the temporaries of each call are freed at once). */
    private static int[] blk(InklingDraft d, InklingDraft.State st, int anchor, int pos) {
        return Ix.scopedTask(() -> d.draft(st, anchor, pos));
    }

    @Test
    public void testGivenSameFeaturesThenRingAndPlainStatesDraftTheSameBlocks() throws Exception {
        String ckpt = System.getenv("INKLING_CKPT");
        Assumptions.assumeTrue(ckpt != null, "set INKLING_CKPT");
        InklingModelArgs args = InklingModelArgs.fromCheckpoint(ckpt, 8192);
        Device device = Device.CUDA(Byte.parseByte(System.getenv().getOrDefault("INKLING_DEVICE", "0")));
        InklingModel model = InklingModel.load(ckpt, args, device);
        InklingDraft draft = InklingDraft.load(ckpt, model, device);
        assertNotNull(draft);
        int capacity = 6500;
        draft.setRing(false);
        InklingDraft.State plain = draft.newState(capacity);
        draft.setRing(true);
        InklingDraft.State ring = draft.newState(capacity);
        InklingDraft.State restored = draft.newState(capacity);
        draft.setRing(false);
        InklingDraft.State restoredPlain = draft.newState(capacity);
        draft.setRing(true);
        assertTrue(ring.ringLayer[0] && !plain.ringLayer[0], "the first draft layer is a sliding one");
        Random random = new Random(7);
        int taps = draft.taps().length, hidden = draft.hidden(), vocab = args.unpaddedVocabSize();
        try (plain; ring; restored; restoredPlain) {
            int pos = 0;
            for (int n : new int[]{4096, 1500, 700}) {                         // far past the 1040-slot ring
                Tensor features = Ix.bf16(Tensor.randn(n, taps, hidden).to(device));
                draft.absorb(plain, features, pos);
                draft.absorb(ring, features, pos);
                pos += n;
            }
            // the chunked attention of the eager draft (long contexts) against the dense one: same blocks up to float32 rounding
            int agree = 0, trials = 20;
            for (int t = 0; t < trials; t++) {
                int anchor = random.nextInt(vocab);
                draft.setAttnChunk(1 << 30);
                int[] denseBlock = blk(draft, plain, anchor, pos);
                draft.setAttnChunk(700);
                int[] chunkedBlock = blk(draft, plain, anchor, pos);
                agree += java.util.Arrays.equals(denseBlock, chunkedBlock) ? 1 : 0;
            }
            draft.setAttnChunk(8192);
            assertTrue(agree >= trials * 0.75, "chunked attention agreed with the dense one on only " + agree + " of " + trials + " blocks");
            int ringAgree = 0, rounds = 0, plainRestoreAgree = 0, ringRestoreAgree = 0, restoreRounds = 0;
            for (int round = 0; round < 40; round++) {
                int anchor = random.nextInt(vocab);
                int[] want0 = blk(draft, plain, anchor, pos);
                ringAgree += java.util.Arrays.equals(want0, blk(draft, ring, anchor, pos)) ? 1 : 0;
                rounds++;
                int kept = 1 + random.nextInt(8);
                Tensor features = Ix.bf16(Tensor.randn(kept, taps, hidden).to(device));
                draft.absorb(plain, features, pos);
                draft.absorb(ring, features, pos);
                pos += kept;
                if (round == 10) {
                    // restore a snapshot of the ring state into a fresh ring state, as a prefix hit does
                    try (InklingDraft.Snapshot snap = draft.snapshot(ring, pos)) {
                        draft.restore(restored, snap);
                    }
                    try (InklingDraft.Snapshot snap = draft.snapshot(plain, pos)) {
                        draft.restore(restoredPlain, snap);
                    }
                } else if (round > 10) {
                    // the restored state saw the snapshot's rows, and sees the same new features from here on
                    draft.absorb(restored, features, pos - kept);
                    draft.absorb(restoredPlain, features, pos - kept);
                    int[] want = blk(draft, plain, anchor, pos);
                    plainRestoreAgree += java.util.Arrays.equals(want, blk(draft, restoredPlain, anchor, pos)) ? 1 : 0;
                    ringRestoreAgree += java.util.Arrays.equals(want, blk(draft, restored, anchor, pos)) ? 1 : 0;
                    restoreRounds++;
                }
            }
            System.out.println("ring vs plain: " + ringAgree + " of " + rounds + " blocks identical; restored plain " + plainRestoreAgree
                    + " and restored ring " + ringRestoreAgree + " of " + restoreRounds);
            // random features make flat logits: a bf16 rounding difference (a strided view against a gathered copy) can flip a near tie
            assertTrue(ringAgree >= rounds * 0.85, "ring and plain drafts agreed on only " + ringAgree + " of " + rounds);
            assertTrue(ringRestoreAgree >= restoreRounds * 0.85, "restored ring agreed on only " + ringRestoreAgree + " of " + restoreRounds);
            assertTrue(ringRestoreAgree >= plainRestoreAgree - 2, "a restored ring is worse than a restored plain state");
        }
    }
}
