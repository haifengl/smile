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
import java.util.List;
import org.junit.jupiter.api.Test;
import smile.deep.Dataset;
import smile.deep.SampleBatch;
import smile.deep.tensor.Device;
import smile.deep.tensor.LeakAssert;
import smile.deep.tensor.Tensor;
import smile.math.MathEx;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Sample order, resume and resource handling of the data loader.
 *
 * @author Haifeng Li
 */
public class DataLoaderTest {
    /** A batch of plain values. */
    record Numbers(List<Long> values) implements Batch {
        @Override
        public Numbers to(Device device) {
            return this;
        }

        @Override
        public void close() { }
    }

    private static SampleSource<Long> range(long n) {
        return new SampleSource<>() {
            @Override
            public long size() {
                return n;
            }

            @Override
            public Long get(long index) {
                return index;
            }
        };
    }

    private static DataLoader<Long, Numbers> shuffled(long seed) {
        return DataLoader.<Long, Numbers>builder(range(10), Numbers::new).batchSize(3).shuffle(seed).build();
    }

    private static List<List<Long>> epoch(BatchDataset<Numbers> data) {
        var batches = new ArrayList<List<Long>>();
        for (var batch : data) {
            batches.add(batch.values());
        }
        return batches;
    }

    private static List<Long> flatten(List<List<Long>> batches) {
        return batches.stream().flatMap(List::stream).toList();
    }

    @Test
    public void testSequentialOrderAndLastBatch() {
        var loader = DataLoader.<Long, Numbers>builder(range(7), Numbers::new).batchSize(3).build();
        assertEquals(List.of(List.of(0L, 1L, 2L), List.of(3L, 4L, 5L), List.of(6L)), epoch(loader));
        var dropping = DataLoader.<Long, Numbers>builder(range(7), Numbers::new).batchSize(3).dropLast(true).build();
        assertEquals(List.of(List.of(0L, 1L, 2L), List.of(3L, 4L, 5L)), epoch(dropping));
    }

    @Test
    public void testSameSeedSameOrderAndEpochsDiffer() {
        var a = shuffled(7);
        var b = shuffled(7);
        var first = epoch(a);
        var second = epoch(a);
        assertEquals(first, epoch(b));
        assertEquals(second, epoch(b));
        assertNotEquals(first, second);
        assertNotEquals(first, epoch(shuffled(8)));
        assertEquals(range0to9(), flatten(first).stream().sorted().toList());
        assertEquals(range0to9(), flatten(second).stream().sorted().toList());
    }

    private static List<Long> range0to9() {
        return Arrays.asList(0L, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
    }

    @Test
    public void testResumeYieldsTheRemainingBatches() {
        var reference = shuffled(7);
        epoch(reference);
        var second = epoch(reference);
        var third = epoch(reference);

        // Stop after each batch of the second epoch and resume in a new loader
        // that was built with another seed.
        for (int stop = 1; stop <= second.size(); stop++) {
            var loader = shuffled(7);
            epoch(loader);
            var iterator = loader.iterator();
            for (int i = 0; i < stop; i++) {
                iterator.next();
            }

            var resumed = shuffled(99);
            resumed.restore(loader.state());
            if (stop < second.size()) {
                assertEquals(second.subList(stop, second.size()), epoch(resumed), "after " + stop);
            }
            assertEquals(third, epoch(resumed), "after " + stop);
        }
    }

    @Test
    public void testUnfinishedEpochIsNotContinued() {
        var reference = shuffled(7);
        epoch(reference);
        var second = epoch(reference);

        var loader = shuffled(7);
        loader.iterator().next();
        assertEquals(second, epoch(loader));
    }

    @Test
    public void testRestoreRejectsAnotherShape() {
        var state = shuffled(7).state();
        var other = DataLoader.<Long, Numbers>builder(range(10), Numbers::new).batchSize(4).build();
        assertThrows(IllegalArgumentException.class, () -> other.restore(state));
        var shorter = DataLoader.<Long, Numbers>builder(range(9), Numbers::new).batchSize(3).build();
        assertThrows(IllegalArgumentException.class, () -> shorter.restore(state));
    }

    @Test
    public void testFailedLoadClosesTheLoadedSamples() {
        var closed = new ArrayList<Long>();
        SampleSource<AutoCloseable> source = new SampleSource<>() {
            @Override
            public long size() {
                return 3;
            }

            @Override
            public AutoCloseable get(long index) {
                if (index == 2) throw new IllegalStateException("broken sample");
                return () -> closed.add(index);
            }
        };
        var loader = DataLoader.<AutoCloseable, Numbers>builder(source, samples -> fail("not collated"))
                .batchSize(3)
                .build();
        var iterator = loader.iterator();
        assertThrows(IllegalStateException.class, iterator::next);
        assertEquals(List.of(0L, 1L), closed);
        assertEquals(0, loader.state().batch());
    }

    private static List<Float> column(Dataset data) {
        var values = new ArrayList<Float>();
        for (var batch : data) {
            try (batch; var copy = batch.to(Device.CPU())) {
                for (float v : copy.data().floatArray()) {
                    values.add(v);
                }
            }
        }
        return values;
    }

    private static Dataset numbers() {
        float[][] x = new float[20][1];
        int[] y = new int[20];
        for (int i = 0; i < 20; i++) {
            x[i][0] = i;
            y[i] = i;
        }
        return Dataset.of(x, y, 6);
    }

    @Test
    public void testDatasetOfArraysResumes() {
        MathEx.setSeed(1234);
        try (var data = numbers()) {
            var first = column(data);
            var state = ((Resumable) data).state();
            var second = column(data);
            assertNotEquals(first, second);

            MathEx.setSeed(1234);
            try (var again = numbers()) {
                assertEquals(first, column(again));
            }
            MathEx.setSeed(5678);
            try (var resumed = numbers()) {
                ((Resumable) resumed).restore(state);
                assertEquals(second, column(resumed));
            }
        }
    }

    @Test
    public void testClose() {
        var data = numbers();
        data.close();
        data.close();
        assertThrows(IllegalStateException.class, data::iterator);
    }

    @Test
    public void testDatasetRejectsDifferentLengths() {
        assertThrows(IllegalArgumentException.class, () -> Dataset.of(new float[2][1], new int[3], 1));
    }

    @Test
    public void testEpochsReleaseTheirMemory() {
        LeakAssert.assertNoLeak(100, () -> {
            try (var data = numbers()) {
                for (SampleBatch batch : data) {
                    try (batch; var copy = batch.to(Device.CPU())) {
                        assertEquals(copy.data().size(0), copy.target().size(0));
                    }
                }
            }
        });
    }
}
