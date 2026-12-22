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
import java.util.List;
import smile.deep.SampleBatch;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;

/**
 * The common ways to combine samples into a batch. A sample is a
 * {@link SampleBatch} holding the tensors of one sample, without the batch
 * dimension. The collates close the samples.
 *
 * @author Haifeng Li
 */
public interface Collates {
    /**
     * Stacks data and targets, which have the same shape in all samples.
     * @return the collate.
     */
    static Collate<SampleBatch, SampleBatch> stack() {
        return samples -> {
            try {
                Tensor data = stack(samples.stream().map(SampleBatch::data).toList());
                try {
                    return new SampleBatch(data, stack(samples.stream().map(SampleBatch::target).toList()));
                } catch (RuntimeException ex) {
                    data.close();
                    throw ex;
                }
            } finally {
                samples.forEach(SampleBatch::close);
            }
        };
    }

    /**
     * Pads the data, sequences of different lengths along the first dimension,
     * to the longest of the batch, and stacks the targets.
     *
     * @param value the padding value.
     * @return the collate.
     */
    static Collate<SampleBatch, PaddedBatch> padded(double value) {
        return samples -> {
            List<Tensor> padded = new ArrayList<>(samples.size());
            try {
                long[] lengths = samples.stream().mapToLong(s -> s.data().size(0)).toArray();
                long longest = java.util.Arrays.stream(lengths).max().orElse(0);
                for (SampleBatch sample : samples) {
                    Tensor x = sample.data();
                    // Pairs of (before, after), from the last dimension to the first.
                    long[] pad = new long[2 * x.dim()];
                    pad[pad.length - 1] = longest - x.size(0);
                    padded.add(Aten.one(AtenOps.CONSTANT_PAD_ND, x, pad, value));
                }
                Tensor data = stack(padded);
                Tensor sizes = null;
                try {
                    sizes = Tensor.of(lengths, lengths.length);
                    return new PaddedBatch(data, sizes, stack(samples.stream().map(SampleBatch::target).toList()));
                } catch (RuntimeException ex) {
                    data.close();
                    if (sizes != null) sizes.close();
                    throw ex;
                }
            } finally {
                padded.forEach(Tensor::close);
                samples.forEach(SampleBatch::close);
            }
        };
    }

    /**
     * Stacks the data and keeps the targets, which may have different shapes,
     * as a list.
     *
     * @return the collate.
     */
    static Collate<SampleBatch, ListBatch> list() {
        return samples -> {
            Tensor data = null;
            try {
                data = stack(samples.stream().map(SampleBatch::data).toList());
                return new ListBatch(data, samples.stream().map(SampleBatch::target).toList());
            } finally {
                // The targets are handed over to the batch.
                for (SampleBatch sample : samples) {
                    sample.data().close();
                    if (data == null) sample.target().close();
                }
            }
        };
    }

    private static Tensor stack(List<Tensor> tensors) {
        return Tensor.stack(0, tensors.toArray(Tensor[]::new));
    }
}
