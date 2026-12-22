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
import java.util.Objects;
import java.util.function.Function;

/**
 * A collection of samples with random access by index. With loader workers,
 * {@link #get} is called from several threads at once.
 *
 * @param <T> the sample type.
 *
 * @author Haifeng Li
 */
public interface SampleSource<T> {
    /**
     * Returns the number of samples.
     * @return the number of samples.
     */
    long size();

    /**
     * Returns a sample.
     * @param index the sample index in {@code [0, size())}.
     * @return the sample.
     */
    T get(long index);

    /**
     * Returns a source that applies a function to the samples when they are
     * loaded. Views such as this don't close the underlying source.
     *
     * @param mapper the function.
     * @param <R> the new sample type.
     * @return the mapped source.
     */
    default <R> SampleSource<R> map(Function<? super T, ? extends R> mapper) {
        SampleSource<T> source = this;
        return new SampleSource<>() {
            @Override
            public long size() {
                return source.size();
            }

            @Override
            public R get(long index) {
                return mapper.apply(source.get(index));
            }
        };
    }

    /**
     * Returns the samples at the given indices.
     *
     * @param indices the indices in this source.
     * @return the subset.
     */
    default SampleSource<T> subset(long... indices) {
        long[] index = indices.clone();
        for (long i : index) {
            Objects.checkIndex(i, size());
        }
        SampleSource<T> source = this;
        return new SampleSource<>() {
            @Override
            public long size() {
                return index.length;
            }

            @Override
            public T get(long i) {
                return source.get(index[Math.toIntExact(i)]);
            }
        };
    }

    /**
     * Splits the samples at random into disjoint subsets, e.g. for training and
     * validation. The same seed gives the same split.
     *
     * @param seed the random seed.
     * @param fractions the share of each subset, which sum to 1.
     * @return the subsets, in the order of the fractions.
     */
    default List<SampleSource<T>> split(long seed, double... fractions) {
        double total = 0;
        for (double fraction : fractions) {
            if (!(fraction >= 0)) throw new IllegalArgumentException("Negative fraction: " + fraction);
            total += fraction;
        }
        if (Math.abs(total - 1) > 1E-9) throw new IllegalArgumentException("The fractions sum to " + total);

        long[] order = Sampler.random().indices(size(), seed, 0);
        List<SampleSource<T>> parts = new ArrayList<>(fractions.length);
        double cumulated = 0;
        int start = 0;
        for (int i = 0; i < fractions.length; i++) {
            cumulated += fractions[i];
            int end = i == fractions.length - 1 ? order.length : (int) Math.round(cumulated * order.length);
            parts.add(subset(Arrays.copyOfRange(order, start, end)));
            start = end;
        }
        return parts;
    }

    /**
     * Returns the samples of several sources one after the other.
     *
     * @param sources the sources.
     * @param <T> the sample type.
     * @return the concatenation.
     */
    static <T> SampleSource<T> concat(List<? extends SampleSource<? extends T>> sources) {
        List<SampleSource<? extends T>> parts = List.copyOf(sources);
        long size = parts.stream().mapToLong(SampleSource::size).sum();
        return new SampleSource<>() {
            @Override
            public long size() {
                return size;
            }

            @Override
            public T get(long index) {
                Objects.checkIndex(index, size);
                long i = index;
                for (var part : parts) {
                    if (i < part.size()) return part.get(i);
                    i -= part.size();
                }
                throw new IllegalStateException("A source shrank");
            }
        };
    }
}
