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
package smile.deep;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import smile.deep.data.Batch;
import smile.deep.data.Collate;
import smile.deep.data.DataLoader;
import smile.deep.data.SampleSource;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A data loader that delivers batches on a device, and the streams and events it uses.
 *
 * @author Haifeng Li
 */
public class DeviceLoaderTest {
    private static final int WIDTH = 1 << 16;

    /** Sample i is i. */
    private static SampleSource<Integer> source(int size) {
        return new SampleSource<>() {
            @Override
            public long size() {
                return size;
            }

            @Override
            public Integer get(long i) {
                return (int) i;
            }
        };
    }

    /** Row k of the data is filled with the k-th sample, and the target is the samples. */
    private static Collate<Integer, SampleBatch> collate(int width) {
        return samples -> {
            float[] data = new float[samples.size() * width];
            long[] target = new long[samples.size()];
            for (int k = 0; k < samples.size(); k++) {
                java.util.Arrays.fill(data, k * width, (k + 1) * width, samples.get(k));
                target[k] = samples.get(k);
            }
            return new SampleBatch(Tensor.of(data, samples.size(), width), Tensor.of(target, target.length));
        };
    }

    private static DataLoader<Integer, SampleBatch> loader(Device device, int size, int workers) {
        return DataLoader.builder(source(size), collate(WIDTH)).batchSize(4).numWorkers(workers).device(device).build();
    }

    /** Returns the sample of every row, computed while the device is busy, and checked at the end. */
    private static void verifyEpoch(DataLoader<Integer, SampleBatch> loader, Device device, Tensor busy, int size) {
        List<Tensor> sums = new ArrayList<>();
        var iterator = loader.iterator();
        while (iterator.hasNext()) {
            Tensor sum;
            var scope = new AutoScope();
            Tensor.push(scope);
            try {
                SampleBatch batch = iterator.next();
                try (batch) {
                    assertEquals(device.type(), batch.data().device().type());
                    assertEquals(device.type(), batch.target().device().type());
                    // Work queued ahead of the reads keeps the stream behind the loader.
                    if (busy != null) {
                        for (int i = 0; i < 4; i++) busy.matmul(busy);
                    }
                    sum = batch.data().sum(1, false);
                    sum = sum.sub(batch.target().to(ScalarType.Float).mul((double) WIDTH));
                    sum.detachFromScopes();
                }
            } finally {
                Tensor.pop();
            }
            sums.add(sum);
        }
        long rows = 0;
        for (Tensor difference : sums) {
            try (difference; Tensor cpu = difference.to(Device.CPU())) {
                for (float v : cpu.floatArray()) assertEquals(0f, v, "batch at row " + rows);
                rows += cpu.size(0);
            }
        }
        assertEquals(size, rows);
    }

    @Test
    void batchesArriveOnTheDevice() {
        for (int workers : new int[] {0, 2}) {
            try (var loader = loader(Device.CPU(), 22, workers)) {
                verifyEpoch(loader, Device.CPU(), null, 22);
            }
        }
    }

    @Test
    void batchesArriveOnCuda() {
        assumeTrue(CUDA.isAvailable());
        Device device = Device.CUDA();
        try (Tensor busy = Tensor.rand(1024, 1024).to(device)) {
            for (int workers : new int[] {0, 1, 4}) {
                try (var loader = loader(device, 202, workers)) {
                    for (int epoch = 0; epoch < 3; epoch++) verifyEpoch(loader, device, busy, 202);
                }
            }
        }
    }

    /** Large copies to an idle device, read at once: the read must wait for the copy. */
    @Test
    void readsWaitForTheCopyOnCuda() {
        assumeTrue(CUDA.isAvailable());
        int width = 1 << 23;
        for (int workers : new int[] {0, 2}) {
            try (var loader = DataLoader.builder(source(12), collate(width)).batchSize(4).numWorkers(workers)
                    .device(Device.CUDA()).build()) {
                // The expected values come from the position, not from the batch: stale data
                // and a stale target would agree with each other.
                int row = 0;
                for (SampleBatch batch : loader) {
                    // The last elements are the last to be copied.
                    try (batch; Tensor tail = batch.data().narrow(1, width - 1, 1); Tensor read = tail.to(Device.CPU())) {
                        for (float value : read.contiguous().floatArray()) assertEquals(row++, value, 0);
                    }
                }
                assertEquals(12, row);
            }
        }
    }

    @Test
    void releasesTheBatchCopiedAheadOnCuda() {
        assumeTrue(CUDA.isAvailable());
        Device device = Device.CUDA();
        long before = CUDA.allocatorStats(0)[0];
        try (var loader = loader(device, 64, 2)) {
            for (int i = 0; i < 5; i++) {
                // Abandoned after two batches, with workers ahead and a batch on the device.
                var iterator = loader.iterator();
                iterator.next().close();
                sleep(50);
                iterator.next().close();
            }
            var state = loader.state();
            assertEquals(4, state.epoch());
            assertEquals(2, state.batch());

            // The position counts delivered batches, not copied ones.
            loader.restore(state);
            try (SampleBatch batch = loader.iterator().next(); Tensor target = batch.target().to(Device.CPU())) {
                assertArrayEquals(new long[] {8, 9, 10, 11}, target.longArray());
            }
        }
        assertEquals(before, CUDA.allocatorStats(0)[0]);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private record Opaque(Tensor data) implements Batch {
        @Override
        public Opaque to(Device device) {
            return new Opaque(data.to(device));
        }

        @Override
        public void close() {
            data.close();
        }
    }

    @Test
    void batchesMustReportTheirTensorsOnCuda() {
        assumeTrue(CUDA.isAvailable());
        Collate<Integer, Opaque> collate = samples -> new Opaque(Tensor.of(new float[] {1}, 1));
        try (var loader = DataLoader.builder(source(4), collate).device(Device.CUDA()).build()) {
            var error = assertThrows(UnsupportedOperationException.class, () -> loader.iterator().next());
            assertTrue(error.getMessage().contains("Batch.tensors()"), error.getMessage());
        }
    }

    @Test
    void streamsNeedCuda() {
        assertThrows(IllegalArgumentException.class, () -> new CudaStream(Device.CPU()));
    }

    @Test
    void copiesOverlapComputationOnCuda() {
        assumeTrue(CUDA.isAvailable());
        Device device = Device.CUDA();
        try (Tensor a = Tensor.rand(4096, 4096).to(device);
             Tensor host = Tensor.zeros(1 << 26).pin();
             CudaStream main = CudaStream.current(device); CudaStream side = new CudaStream(device);
             CudaEvent start = new CudaEvent(true); CudaEvent computed = new CudaEvent(true);
             CudaEvent copyStart = new CudaEvent(true); CudaEvent copyEnd = new CudaEvent(true)) {
            a.matmul(a).close(); // warm up
            main.synchronize();

            start.record(main);
            for (int i = 0; i < 20; i++) a.matmul(a).close();
            computed.record(main);
            Tensor copy;
            try (var guard = side.use()) {
                copyStart.record(side);
                copy = host.to(device, true);
                copyEnd.record(side);
            }
            main.synchronize();
            side.synchronize();
            assertTrue(side.query());
            assertTrue(copyEnd.query());

            double compute = start.elapsedMillis(computed);
            double began = start.elapsedMillis(copyStart);
            double copying = copyStart.elapsedMillis(copyEnd);
            System.out.printf("compute %.1f ms; copy of 256 MB started at %.1f ms and took %.1f ms%n",
                    compute, began, copying);
            assertTrue(copying > 0);
            assertTrue(began < compute, "the copy waited for the computation");
            copy.close();
        }
    }
}
