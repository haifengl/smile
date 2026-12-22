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

import java.util.List;
import smile.deep.data.SampleSource;
import smile.deep.tensor.Index;
import smile.deep.tensor.Tensor;

/**
 * Samples that are the rows of a data tensor and a target tensor. A sample is
 * its row index, so that a batch is gathered with one index operation per tensor.
 *
 * @author Haifeng Li
 */
record TensorSource(Tensor data, Tensor target) implements SampleSource<Long>, AutoCloseable {
    TensorSource {
        if (data.size(0) != target.size(0)) {
            throw new IllegalArgumentException("data has " + data.size(0) + " samples but target has " + target.size(0));
        }
    }

    @Override
    public long size() {
        return data.size(0);
    }

    @Override
    public Long get(long index) {
        return index;
    }

    SampleBatch collate(List<Long> rows) {
        long[] index = new long[rows.size()];
        for (int i = 0; i < index.length; i++) {
            index[i] = rows.get(i);
        }

        try (var idx = Index.of(index)) {
            Tensor x = data.get(idx);
            try {
                return new SampleBatch(x, target.get(idx));
            } catch (RuntimeException ex) {
                x.close();
                throw ex;
            }
        }
    }

    @Override
    public void close() {
        data.close();
        target.close();
    }
}
