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
package smile.deep.data;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import smile.deep.CUDA;
import smile.deep.SampleBatch;
import smile.deep.tensor.Device;
import smile.deep.tensor.LeakAssert;
import smile.deep.tensor.Tensor;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Loader workers, collates, samplers, sources and stream loading.
 *
 * @author Haifeng Li
 */
public class DataPipelineTest {
    /** A batch that counts how many batches are open. */
    private static final class Counted implements Batch {
        private final AtomicInteger open;
        private final AtomicBoolean closed = new AtomicBoolean();
        final List<Long> values;

        Counted(List<Long> values, AtomicInteger open) {
            this.values = values;
            this.open = open;
            open.incrementAndGet();
        }

        @Override
        public Counted to(Device device) {
            return new Counted(values, open);
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) open.decrementAndGet();
        }
    }

    /** Samples that take a random time, so that workers finish out of order. */
    private static SampleSource<Long> jittery(long n) {
        return new SampleSource<>() {
            @Override
            public long size() {
                return n;
            }

            @Override
            public Long get(long index) {
                try {
                    Thread.sleep(0, ThreadLocalRandom.current().nextInt(500_000));
                } catch (InterruptedException ex) {
                    throw new IllegalStateException(ex);
                }
                return index;
            }
        };
    }

    private static DataLoader<Long, Counted> loader(int workers, AtomicInteger open) {
        return DataLoader.<Long, Counted>builder(jittery(50), values -> new Counted(values, open))
                .batchSize(4)
                .shuffle(3)
                .numWorkers(workers)
                .build();
    }

    private static List<List<Long>> drain(Iterator<Counted> batches) {
        var values = new ArrayList<List<Long>>();
        while (batches.hasNext()) {
            try (var batch = batches.next()) {
                values.add(batch.values);
            }
        }
        return values;
    }

    @Test
    public void testSameOrderForAnyNumberOfWorkers() {
        var open = new AtomicInteger();
        try (var inline = loader(0, open); var one = loader(1, open); var four = loader(4, open)) {
            for (int epoch = 0; epoch < 3; epoch++) {
                var expected = drain(inline.iterator());
                assertEquals(expected, drain(one.iterator()));
                assertEquals(expected, drain(four.iterator()));
            }
        }
        assertEquals(0, open.get());
    }

    @Test
    public void testResumeWithWorkers() {
        var open = new AtomicInteger();
        try (var loader = loader(3, open); var resumed = loader(3, open)) {
            var batches = loader.iterator();
            for (int i = 0; i < 5; i++) batches.next().close();
            var state = loader.state();
            assertEquals(5, state.batch());   // the batches prepared ahead don't count
            var rest = drain(batches);

            resumed.iterator();   // a restore discards what was prepared before
            resumed.restore(state);
            assertEquals(rest, drain(resumed.iterator()));
        }
        assertEquals(0, open.get());
    }

    @Test
    public void testClosingInTheMiddleOfAnEpochReleasesEverything() {
        var open = new AtomicInteger();
        var loader = loader(4, open);
        var abandoned = loader.iterator();
        abandoned.next().close();
        var current = loader.iterator();   // releases what was prepared for the first
        current.next().close();
        var first = abandoned.next();      // the superseded iterator still works
        first.close();
        loader.close();
        assertEquals(0, open.get());
        assertThrows(IllegalStateException.class, current::next);
        assertThrows(IllegalStateException.class, loader::iterator);
    }

    @Test
    public void testWorkerFailureIsRethrownAndRetried() {
        var broken = new AtomicBoolean(true);
        var open = new AtomicInteger();
        var source = jittery(20).map(i -> {
            if (i == 9 && broken.get()) throw new IllegalArgumentException("broken sample");
            return i;
        });
        try (var loader = DataLoader.<Long, Counted>builder(source, values -> new Counted(values, open))
                .batchSize(4).numWorkers(3).build()) {
            var batches = loader.iterator();
            batches.next().close();
            batches.next().close();
            var ex = assertThrows(IllegalArgumentException.class, batches::next);
            assertEquals("broken sample", ex.getMessage());
            assertEquals(2, loader.state().batch());
            broken.set(false);
            assertEquals(List.of(8L, 9L, 10L, 11L), drain(batches).getFirst());
        }
        assertEquals(0, open.get());
    }

    private static SampleSource<SampleBatch> sequences(int... lengths) {
        return new SampleSource<>() {
            @Override
            public long size() {
                return lengths.length;
            }

            @Override
            public SampleBatch get(long index) {
                int length = lengths[(int) index];
                long[] values = new long[length];
                Arrays.fill(values, index + 1);
                return new SampleBatch(Tensor.of(values, length), Tensor.of(new long[]{index}, 1).squeeze(0));
            }
        };
    }

    @Test
    public void testStackCollate() {
        try (var loader = DataLoader.builder(sequences(2, 2, 2), Collates.stack()).batchSize(3).numWorkers(2).build();
             var batch = loader.iterator().next()) {
            assertArrayEquals(new long[]{3, 2}, batch.data().shape());
            assertArrayEquals(new long[]{1, 1, 2, 2, 3, 3}, batch.data().longArray());
            assertArrayEquals(new long[]{0, 1, 2}, batch.target().longArray());
        }
    }

    @Test
    public void testPaddedCollate() {
        try (var loader = DataLoader.builder(sequences(1, 3, 2), Collates.padded(0)).batchSize(3).build();
             var batch = loader.iterator().next()) {
            assertArrayEquals(new long[]{3, 3}, batch.data().shape());
            assertArrayEquals(new long[]{1, 0, 0, 2, 2, 2, 3, 3, 0}, batch.data().longArray());
            assertArrayEquals(new long[]{1, 3, 2}, batch.lengths().longArray());
            assertArrayEquals(new long[]{0, 1, 2}, batch.target().longArray());
        }
    }

    @Test
    public void testListCollateKeepsRaggedTargets() {
        SampleSource<SampleBatch> source = new SampleSource<>() {
            @Override
            public long size() {
                return 2;
            }

            @Override
            public SampleBatch get(long index) {
                return new SampleBatch(Tensor.of(new float[]{index, index}, 2), Tensor.ones(index + 1, 4));
            }
        };
        try (var loader = DataLoader.builder(source, Collates.list()).batchSize(2).build();
             var batch = loader.iterator().next()) {
            assertArrayEquals(new long[]{2, 2}, batch.data().shape());
            assertArrayEquals(new long[]{1, 4}, batch.targets().get(0).shape());
            assertArrayEquals(new long[]{2, 4}, batch.targets().get(1).shape());
        }
    }

    private static List<Long> values(SampleSource<Long> source) {
        var values = new ArrayList<Long>();
        for (long i = 0; i < source.size(); i++) values.add(source.get(i));
        return values;
    }

    @Test
    public void testSourceViews() {
        var source = jittery(10);
        assertEquals(List.of(7L, 2L), values(source.subset(7, 2)));
        assertEquals(List.of(70L, 20L), values(source.subset(7, 2).map(i -> i * 10)));
        assertEquals(List.of(7L, 2L, 0L), values(SampleSource.concat(List.of(source.subset(7, 2), source.subset(0)))));
        assertThrows(IndexOutOfBoundsException.class, () -> source.subset(10));

        var parts = source.split(5, 0.7, 0.3);
        assertEquals(7, parts.get(0).size());
        assertEquals(3, parts.get(1).size());
        var all = new ArrayList<>(values(parts.get(0)));
        all.addAll(values(parts.get(1)));
        Collections.sort(all);
        assertEquals(values(source), all);
        assertEquals(values(parts.get(1)), values(source.split(5, 0.7, 0.3).get(1)));
        assertThrows(IllegalArgumentException.class, () -> source.split(5, 0.7, 0.7));
    }

    @Test
    public void testSamplers() {
        long[] subset = {1, 3, 5, 7};
        assertArrayEquals(subset, Sampler.subset(subset, false).indices(10, 1, 0));
        long[] shuffled = Sampler.subset(subset, true).indices(10, 1, 0);
        assertArrayEquals(shuffled, Sampler.subset(subset, true).indices(10, 1, 0));
        Arrays.sort(shuffled);
        assertArrayEquals(subset, shuffled);

        var weighted = Sampler.weighted(new double[]{0, 1, 3, 0}, 4000);
        long[] drawn = weighted.indices(4, 1, 0);
        assertArrayEquals(drawn, weighted.indices(4, 1, 0));
        long ones = Arrays.stream(drawn).filter(i -> i == 1).count();
        assertEquals(4000, ones + Arrays.stream(drawn).filter(i -> i == 2).count());
        assertEquals(1000, ones, 150);
        assertThrows(IllegalArgumentException.class, () -> weighted.indices(5, 1, 0));
    }

    @Test
    public void testStreamLoader() {
        var closed = new AtomicInteger();
        class Stream implements Iterator<Long>, AutoCloseable {
            long next = 0;
            @Override public boolean hasNext() { return next < 7; }
            @Override public Long next() { return next++; }
            @Override public void close() { closed.incrementAndGet(); }
        }
        StreamSource<Long> source = Stream::new;
        var open = new AtomicInteger();
        Collate<Long, Counted> collate = values -> new Counted(values, open);

        try (var loader = new StreamLoader<>(source, collate, 3, false)) {
            assertEquals(-1, loader.size());
            var expected = List.of(List.of(0L, 1L, 2L), List.of(3L, 4L, 5L), List.of(6L));
            assertEquals(expected, drain(loader.iterator()));
            assertEquals(1, closed.get());
            loader.iterator().next().close();   // left open until the loader closes
        }
        assertEquals(2, closed.get());
        try (var dropping = new StreamLoader<>(source, collate, 3, true)) {
            assertEquals(2, drain(dropping.iterator()).size());
        }
        assertEquals(0, open.get());
    }

    @Test
    public void testWorkersReleaseTheirMemory() {
        LeakAssert.assertNoLeak(50, () -> {
            try (var loader = DataLoader.builder(sequences(2, 2, 2, 2, 2, 2), Collates.stack())
                    .batchSize(2).numWorkers(2).pinMemory(true).build()) {
                loader.iterator().next().close();   // the others are released by close
            }
        });
    }

    @Test
    public void testPinnedBatchesMoveToCuda() {
        assumeTrue(CUDA.isAvailable());
        try (var loader = DataLoader.builder(sequences(2, 2), Collates.stack())
                     .batchSize(2).numWorkers(2).pinMemory(true).build();
             var batch = loader.iterator().next()) {
            SampleBatch moved = batch.to(Device.CUDA(), true);
            batch.close();   // the pinned source may be released while the copy is in flight
            try (moved; var back = moved.to(Device.CPU(), true)) {
                assertTrue(moved.data().device().isCUDA());
                assertArrayEquals(new long[]{1, 1, 2, 2}, back.data().longArray());
            }
        }
    }
}
