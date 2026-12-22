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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import smile.deep.CUDA;

/**
 * Loads mini-batches from a {@link SampleSource}.
 *
 * <p>By default, samples are loaded and collated on the calling thread. With
 * {@link Builder#numWorkers workers}, each worker thread prepares whole batches
 * ahead of time, and they are delivered in the same order as without workers.
 * The source and the collate are then used by several threads at once, and the
 * batches aren't tracked by the {@code AutoScope}s of the calling thread.
 *
 * <p>Each iterator passes over one epoch. A new iterator starts the next epoch,
 * whether or not the previous one was run to its end. The position that
 * {@link #state()} reports, and that {@link #restore} sets, is that of the
 * latest iterator.
 *
 * <p>Closing the loader closes the source if it is {@link AutoCloseable}.
 *
 * @param <T> the sample type.
 * @param <B> the batch type.
 *
 * @author Haifeng Li
 */
public final class DataLoader<T, B extends Batch> implements BatchDataset<B>, Resumable {
    private final SampleSource<T> source;
    private final Collate<T, B> collate;
    private final Sampler sampler;
    private final int batchSize;
    private final boolean dropLast;
    private final int numWorkers;
    private final int prefetch;
    private final boolean pinMemory;
    /** The batches being prepared, of each iterator that has some. */
    private final Set<Deque<Task>> prefetching = Collections.newSetFromMap(new IdentityHashMap<>());
    private ThreadPoolExecutor executor;
    private Deque<Task> previous;
    private long seed;
    private long epoch;
    private long batch;
    private boolean restored;
    private boolean closed;
    private Object latest;

    private DataLoader(Builder<T, B> builder) {
        this.source = builder.source;
        this.collate = builder.collate;
        this.sampler = builder.sampler;
        this.seed = builder.seed;
        this.batchSize = builder.batchSize;
        this.dropLast = builder.dropLast;
        this.numWorkers = builder.numWorkers;
        this.prefetch = builder.numWorkers * builder.prefetchFactor;
        this.pinMemory = builder.pinMemory && CUDA.isAvailable();
    }

    /**
     * Returns a builder. The defaults are batches of one sample, in order,
     * including a smaller last batch.
     *
     * @param source the samples.
     * @param collate combines samples into a batch.
     * @param <T> the sample type.
     * @param <B> the batch type.
     * @return the builder.
     */
    public static <T, B extends Batch> Builder<T, B> builder(SampleSource<T> source, Collate<T, B> collate) {
        return new Builder<>(source, collate);
    }

    @Override
    public long size() {
        return source.size();
    }

    @Override
    public DataLoaderState state() {
        return new DataLoaderState(seed, source.size(), batchSize, epoch, batch);
    }

    @Override
    public void restore(DataLoaderState state) {
        if (state.size() != source.size() || state.batchSize() != batchSize) {
            throw new IllegalArgumentException("The state of " + state.size() + " samples in batches of " + state.batchSize()
                    + " doesn't fit a loader of " + source.size() + " samples in batches of " + batchSize);
        }
        if (state.epoch() < 0 || state.batch() < 0) {
            throw new IllegalArgumentException("Negative position: " + state);
        }
        seed = state.seed();
        epoch = state.epoch();
        batch = state.batch();
        restored = true;
        latest = null;
        release(previous);
    }

    @Override
    public Iterator<B> iterator() {
        checkOpen();
        if (!restored && batch > 0) {
            epoch++;
            batch = 0;
        }
        restored = false;

        long[] index = sampler.indices(source.size(), seed, epoch);
        long batches = dropLast ? index.length / batchSize : (index.length + (long) batchSize - 1) / batchSize;
        Object id = new Object();
        latest = id;
        long first = batch;
        long current = epoch;

        // The batches prepared for the superseded iterator are no longer wanted.
        release(previous);
        Deque<Task> queue = new ArrayDeque<>();
        previous = queue;
        fill(queue, index, first, batches);

        return new Iterator<>() {
            private long next = first;

            @Override
            public boolean hasNext() {
                return next < batches;
            }

            @Override
            public B next() {
                if (!hasNext()) {
                    throw new NoSuchElementException("No more batches");
                }
                checkOpen();
                B result;
                if (numWorkers == 0) {
                    result = pinned(load(index, next, null));
                } else {
                    fill(queue, index, next, batches);
                    result = take(queue);
                }
                next++;
                fill(queue, index, next, batches);
                if (latest == id) {
                    boolean end = next == batches;
                    epoch = end ? current + 1 : current;
                    batch = end ? 0 : next;
                }
                return result;
            }
        };
    }

    /** A batch being prepared by a worker. */
    private final class Task extends FutureTask<B> {
        private final AtomicBoolean cancelled;

        private Task(long[] index, long k, AtomicBoolean cancelled) {
            super(() -> {
                B batch = load(index, k, cancelled);
                return batch == null ? null : pinned(batch);
            });
            this.cancelled = cancelled;
        }
    }

    /** Submits batches until {@link #prefetch} of them are in the queue. */
    private void fill(Deque<Task> queue, long[] index, long next, long batches) {
        if (numWorkers == 0) return;
        for (long k = next + queue.size(); k < batches && queue.size() < prefetch; k++) {
            if (executor == null) {
                executor = new ThreadPoolExecutor(numWorkers, numWorkers, 30, TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(), Thread.ofPlatform().name("data-loader-", 0).daemon().factory());
                executor.allowCoreThreadTimeOut(true);
            }
            Task task = new Task(index, k, new AtomicBoolean());
            queue.add(task);
            prefetching.add(queue);
            executor.execute(task);
        }
    }

    /** Waits for the next batch of a queue. */
    private B take(Deque<Task> queue) {
        Task task = queue.peek();
        try {
            B result = task.get();
            queue.poll();
            if (queue.isEmpty()) prefetching.remove(queue);
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading data", ex);
        } catch (ExecutionException ex) {
            release(queue);
            if (ex.getCause() instanceof RuntimeException cause) throw cause;
            if (ex.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException("Failed to load a batch", ex.getCause());
        }
    }

    /** Closes the batches of a queue, waiting for those being prepared. */
    private void release(Deque<Task> queue) {
        if (queue == null) return;
        queue.forEach(task -> task.cancelled.set(true));
        boolean interrupted = false;
        for (Task task = queue.poll(); task != null; task = queue.poll()) {
            while (true) {
                try {
                    B result = task.get();
                    if (result != null) result.close();
                    break;
                } catch (InterruptedException ex) {
                    interrupted = true;
                } catch (ExecutionException ex) {
                    break; // nothing was produced
                }
            }
        }
        prefetching.remove(queue);
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Returns the samples of batch k collated, or null if cancelled. */
    private B load(long[] index, long k, AtomicBoolean cancelled) {
        int start = Math.toIntExact(k * batchSize);
        int end = (int) Math.min(start + (long) batchSize, index.length);
        List<T> samples = new ArrayList<>(end - start);
        try {
            for (int i = start; i < end; i++) {
                if (cancelled != null && cancelled.get()) {
                    Samples.close(samples);
                    return null;
                }
                samples.add(source.get(index[i]));
            }
        } catch (RuntimeException ex) {
            try {
                Samples.close(samples);
            } catch (RuntimeException suppressed) {
                ex.addSuppressed(suppressed);
            }
            throw ex;
        }
        return collate.collate(samples);
    }

    @SuppressWarnings("unchecked")
    private B pinned(B batch) {
        if (!pinMemory) return batch;
        B result = null;
        try {
            result = (B) batch.pin();
            return result;
        } finally {
            if (result != batch) batch.close();
        }
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("The data loader is closed");
        }
    }

    /** Releases the batches prepared ahead, stops the workers and closes the source. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        new ArrayList<>(prefetching).forEach(this::release);
        if (executor != null) executor.shutdown();
        Samples.close(List.of(source));
    }

    /**
     * The builder of a data loader.
     *
     * @param <T> the sample type.
     * @param <B> the batch type.
     */
    public static final class Builder<T, B extends Batch> {
        private final SampleSource<T> source;
        private final Collate<T, B> collate;
        private Sampler sampler = Sampler.sequential();
        private long seed;
        private int batchSize = 1;
        private boolean dropLast;
        private int numWorkers = 0;
        private int prefetchFactor = 2;
        private boolean pinMemory;

        private Builder(SampleSource<T> source, Collate<T, B> collate) {
            this.source = Objects.requireNonNull(source);
            this.collate = Objects.requireNonNull(collate);
        }

        /**
         * Sets the mini-batch size.
         * @param batchSize the mini-batch size.
         * @return this builder.
         */
        public Builder<T, B> batchSize(int batchSize) {
            if (batchSize <= 0) throw new IllegalArgumentException("batch size must be positive: " + batchSize);
            this.batchSize = batchSize;
            return this;
        }

        /**
         * Visits the samples in a random order, different in each epoch.
         * The same seed gives the same sequence of orders.
         * @param seed the shuffling seed.
         * @return this builder.
         */
        public Builder<T, B> shuffle(long seed) {
            return sampler(Sampler.random(), seed);
        }

        /**
         * Sets the sampler.
         * @param sampler the sampler.
         * @param seed the seed passed to the sampler.
         * @return this builder.
         */
        public Builder<T, B> sampler(Sampler sampler, long seed) {
            this.sampler = Objects.requireNonNull(sampler);
            this.seed = seed;
            return this;
        }

        /**
         * Sets whether to skip the last batch of an epoch when it is smaller
         * than the batch size.
         * @param dropLast true to skip it.
         * @return this builder.
         */
        public Builder<T, B> dropLast(boolean dropLast) {
            this.dropLast = dropLast;
            return this;
        }

        /**
         * Sets the number of threads that prepare batches ahead of time. The
         * default, 0, loads on the calling thread.
         * @param numWorkers the number of threads.
         * @return this builder.
         */
        public Builder<T, B> numWorkers(int numWorkers) {
            if (numWorkers < 0) throw new IllegalArgumentException("numWorkers must not be negative: " + numWorkers);
            this.numWorkers = numWorkers;
            return this;
        }

        /**
         * Sets the number of batches prepared ahead per worker. The default is 2.
         * @param prefetchFactor the number of batches per worker.
         * @return this builder.
         */
        public Builder<T, B> prefetchFactor(int prefetchFactor) {
            if (prefetchFactor <= 0) throw new IllegalArgumentException("prefetchFactor must be positive: " + prefetchFactor);
            this.prefetchFactor = prefetchFactor;
            return this;
        }

        /**
         * Copies each batch to pinned host memory, from which it can be moved to
         * a CUDA device asynchronously. It has no effect without CUDA.
         * @param pinMemory true to pin the batches.
         * @return this builder.
         */
        public Builder<T, B> pinMemory(boolean pinMemory) {
            this.pinMemory = pinMemory;
            return this;
        }

        /**
         * Returns the data loader.
         * @return the data loader.
         */
        public DataLoader<T, B> build() {
            return new DataLoader<>(this);
        }
    }
}
