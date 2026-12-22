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
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Loads mini-batches from a {@link SampleSource}. Samples are loaded on the
 * calling thread.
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
                B result = load(index, next++);
                if (latest == id) {
                    boolean end = next == batches;
                    epoch = end ? current + 1 : current;
                    batch = end ? 0 : next;
                }
                return result;
            }
        };
    }

    private B load(long[] index, long k) {
        int start = Math.toIntExact(k * batchSize);
        int end = (int) Math.min(start + (long) batchSize, index.length);
        List<T> samples = new ArrayList<>(end - start);
        try {
            for (int i = start; i < end; i++) {
                samples.add(source.get(index[i]));
            }
        } catch (RuntimeException ex) {
            for (T sample : samples) {
                if (sample instanceof AutoCloseable resource) {
                    try {
                        resource.close();
                    } catch (Exception suppressed) {
                        ex.addSuppressed(suppressed);
                    }
                }
            }
            throw ex;
        }
        return collate.collate(samples);
    }

    private void checkOpen() {
        if (closed) {
            throw new IllegalStateException("The data loader is closed");
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        if (source instanceof AutoCloseable resource) {
            try {
                resource.close();
            } catch (RuntimeException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to close the data source", ex);
            }
        }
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
         * Returns the data loader.
         * @return the data loader.
         */
        public DataLoader<T, B> build() {
            return new DataLoader<>(this);
        }
    }
}
