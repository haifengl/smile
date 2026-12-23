/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.metric;

import java.util.Objects;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * Helpers of the metrics.
 *
 * @author Haifeng Li
 */
final class Metrics {
    private Metrics() {
    }

    /** Returns the other metric, if it can be merged into this one. */
    @SuppressWarnings("unchecked")
    static <T extends Metric> T same(T self, Metric other) {
        Objects.requireNonNull(other, "other");
        if (other == self || other.getClass() != self.getClass() || !other.name().equals(self.name())) {
            throw new IllegalArgumentException("Cannot merge " + other.name() + " into " + self.name());
        }
        return (T) other;
    }

    /** Adds to a state, which is null before the first update and belongs to no scope. */
    static Tensor add(Tensor state, Tensor value) {
        if (state == null) {
            Tensor copy = value.copy();
            copy.detachFromScopes();
            return copy;
        }
        state.add_(value);
        return state;
    }

    /** Returns the values of a tensor as doubles. */
    static double[] values(Tensor t) {
        try (Tensor cpu = t.to(Device.CPU()); Tensor doubles = cpu.to(ScalarType.Double);
             Tensor dense = doubles.contiguous()) {
            return dense.doubleArray();
        }
    }

    /**
     * Returns the predicted classes: the index of the largest score if the output has a class
     * dimension, the thresholded value if it is a probability, or else the output itself.
     */
    static Tensor classes(Tensor output, Tensor target, double threshold) {
        if (output.dim() == target.dim() + 1) {
            return output.argmax(1, false);
        }
        return switch (output.dtype()) {
            case Half, BFloat16, Float, Double -> {
                try (Tensor positive = output.ge(threshold)) {
                    yield positive.to(ScalarType.Int64);
                }
            }
            default -> output.to(ScalarType.Int64);
        };
    }
}
