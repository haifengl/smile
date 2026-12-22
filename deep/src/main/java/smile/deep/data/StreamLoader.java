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
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;

/**
 * Loads mini-batches from a {@link StreamSource}, in its order, on the calling
 * thread. A stream can't be shuffled or resumed.
 *
 * @param <T> the sample type.
 * @param <B> the batch type.
 *
 * @author Haifeng Li
 */
public final class StreamLoader<T, B extends Batch> implements BatchDataset<B> {
    private final StreamSource<T> source;
    private final Collate<T, B> collate;
    private final int batchSize;
    private final boolean dropLast;
    private final Set<Iterator<T>> open = new HashSet<>();
    private boolean closed;

    /**
     * Constructor.
     *
     * @param source the samples.
     * @param collate combines samples into a batch.
     * @param batchSize the mini-batch size.
     * @param dropLast whether to skip a smaller last batch.
     */
    public StreamLoader(StreamSource<T> source, Collate<T, B> collate, int batchSize, boolean dropLast) {
        if (batchSize <= 0) throw new IllegalArgumentException("batch size must be positive: " + batchSize);
        this.source = Objects.requireNonNull(source);
        this.collate = Objects.requireNonNull(collate);
        this.batchSize = batchSize;
        this.dropLast = dropLast;
    }

    @Override
    public long size() {
        return source.size();
    }

    @Override
    public Iterator<B> iterator() {
        if (closed) throw new IllegalStateException("The data loader is closed");
        Iterator<T> samples = source.iterator();
        open.add(samples);
        return new Iterator<>() {
            private final List<T> buffer = new ArrayList<>(batchSize);

            @Override
            public boolean hasNext() {
                if (closed) return false;
                while (buffer.size() < batchSize && open.contains(samples)) {
                    if (samples.hasNext()) {
                        buffer.add(samples.next());
                    } else {
                        release(samples);
                    }
                }
                if (dropLast && buffer.size() < batchSize) {
                    Samples.close(buffer);
                    buffer.clear();
                }
                return !buffer.isEmpty();
            }

            @Override
            public B next() {
                if (!hasNext()) throw new NoSuchElementException("No more batches");
                var batch = List.copyOf(buffer);
                buffer.clear();
                return collate.collate(batch);
            }
        };
    }

    private void release(Iterator<T> samples) {
        if (open.remove(samples)) {
            Samples.close(List.of(samples));
        }
    }

    /** Closes the iterators that weren't run to their end, and the source if it is {@code AutoCloseable}. */
    @Override
    public void close() {
        if (closed) return;
        closed = true;
        new ArrayList<>(open).forEach(this::release);
        Samples.close(List.of(source));
    }
}
