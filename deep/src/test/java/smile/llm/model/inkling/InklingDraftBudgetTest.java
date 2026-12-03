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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link DraftBudget}: the byte budget shared by the draft contexts of all requests, and the per-token cost it is spent in
 * (no GPU).
 *
 * @author Haifeng Li
 */
public class InklingDraftBudgetTest {
    @Test
    public void testGivenBudgetWhenReservingThenItStopsAtTheLimitAndReleaseGivesBack() {
        DraftBudget b = new DraftBudget(100);
        assertTrue(b.tryReserve(60));
        assertFalse(b.tryReserve(41), "60 + 41 exceeds 100");
        assertEquals(60, b.used(), "a refused reservation reserves nothing");
        assertTrue(b.tryReserve(40), "exactly the limit fits");
        assertFalse(b.tryReserve(1));
        b.release(60);
        assertEquals(40, b.used());
        assertTrue(b.tryReserve(60));
        assertEquals(100, b.limit());
    }

    @Test
    public void testGivenBadArgumentsThenTheyAreHandledSafely() {
        DraftBudget b = new DraftBudget(10);
        assertFalse(b.tryReserve(-1));
        assertTrue(b.tryReserve(0));
        b.release(5);
        assertEquals(0, b.used(), "releasing more than reserved does not go negative");
        b.release(-3);
        assertEquals(0, b.used());
        assertFalse(new DraftBudget(-5).tryReserve(1), "a negative limit is an empty budget");
    }

    @Test
    public void testGivenManyThreadsThenTheBudgetIsNeverExceeded() throws Exception {
        DraftBudget b = new DraftBudget(1000);
        AtomicInteger granted = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            Thread th = new Thread(() -> {
                for (int i = 0; i < 100; i++) {
                    if (b.tryReserve(10)) {
                        granted.incrementAndGet();
                    }
                }
            });
            threads.add(th);
            th.start();
        }
        for (Thread th : threads) {
            th.join();
        }
        assertEquals(100, granted.get(), "1000 / 10 reservations fit, whatever the interleaving");
        assertEquals(1000, b.used());
    }

    @Test
    public void testGivenSmallDraftConfigThenContextCostsTwentyKiBPerToken() {
        // Inkling-2-Small's mtp_config: 5 layers (0, 1, 3, 4 sliding with a 1024 window), 48 heads, 8 KV heads of 128 dims;
        // K and V in bf16
        InklingDraft.Config c = new InklingDraft.Config(4608, 5, 48, 8, 128, 18432, 1e-6, 1e6,
                new int[]{0, 1, 3, 4}, 1024, 8, 256, new int[]{5, 11, 17, 23, 29, 35, 41, 48});
        assertEquals(20 * 1024, InklingDraft.bytesPerToken(c));
        // the default budget holds four requests of the former 65536-token limit, or one of ~260k tokens
        long budget = 5120L << 20;
        assertEquals(4, budget / (65536L * 20 * 1024));
        assertEquals(262144, budget / (20 * 1024));
    }
}
