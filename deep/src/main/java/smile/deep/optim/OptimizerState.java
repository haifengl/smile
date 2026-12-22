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
package smile.deep.optim;

import java.util.Map;
import smile.deep.tensor.Tensor;

/**
 * A snapshot of an optimizer, in a form that {@code SafeTensors} can persist: the scalars as its metadata.
 *
 * @param tensors the state tensors, keyed "parameter-index.slot".
 * @param scalars the optimizer class, group options and step counts.
 * @author Haifeng Li
 */
public record OptimizerState(Map<String, Tensor> tensors, Map<String, String> scalars) implements AutoCloseable {
    @Override
    public void close() {
        tensors.values().forEach(Tensor::close);
    }
}
