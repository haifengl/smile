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

import java.util.Random;

/**
 * Decides the order in which an epoch visits the samples. A sampler is a pure
 * function of its arguments, so the order can be reproduced, and a loader can
 * resume, from the seed and the epoch alone. The order doesn't depend on the
 * LibTorch or {@code MathEx} random number generators.
 *
 * @author Haifeng Li
 */
@FunctionalInterface
public interface Sampler {
    /**
     * Returns the sample indices of an epoch.
     *
     * @param size the number of samples in the source.
     * @param seed the random seed.
     * @param epoch the epoch, starting at 0.
     * @return the sample indices in visiting order.
     */
    long[] indices(long size, long seed, long epoch);

    /**
     * Returns the sampler that visits the samples in their order.
     * @return the sequential sampler.
     */
    static Sampler sequential() {
        return (size, seed, epoch) -> {
            long[] index = new long[Math.toIntExact(size)];
            for (int i = 0; i < index.length; i++) {
                index[i] = i;
            }
            return index;
        };
    }

    /**
     * Returns the sampler that visits every sample once in a random order,
     * which is different in each epoch.
     * @return the shuffling sampler.
     */
    static Sampler random() {
        return (size, seed, epoch) -> {
            long[] index = sequential().indices(size, seed, epoch);
            // Scrambles seed and epoch (SplitMix64 finalizer), as Random
            // produces correlated first values for nearby seeds.
            long z = seed + (epoch + 1) * 0x9E3779B97F4A7C15L;
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            // java.util.Random because its sequence is part of the Java
            // specification: a checkpoint resumes the same on another JVM.
            var random = new Random(z ^ (z >>> 31));
            for (int i = index.length - 1; i > 0; i--) {
                int j = random.nextInt(i + 1);
                long t = index[i];
                index[i] = index[j];
                index[j] = t;
            }
            return index;
        };
    }
}
