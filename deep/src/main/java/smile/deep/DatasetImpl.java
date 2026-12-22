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

import java.util.Iterator;
import smile.deep.data.DataLoader;
import smile.deep.data.DataLoaderState;
import smile.deep.data.Resumable;

/**
 * The dataset view of a data loader.
 *
 * @author Haifeng Li
 */
class DatasetImpl implements Dataset, Resumable {
    private final DataLoader<?, SampleBatch> loader;

    DatasetImpl(DataLoader<?, SampleBatch> loader) {
        this.loader = loader;
    }

    @Override
    public long size() {
        return loader.size();
    }

    @Override
    public Iterator<SampleBatch> iterator() {
        return loader.iterator();
    }

    @Override
    public DataLoaderState state() {
        return loader.state();
    }

    @Override
    public void restore(DataLoaderState state) {
        loader.restore(state);
    }

    @Override
    public void close() {
        loader.close();
    }
}
