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
package smile.deep.layer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import smile.deep.tensor.Tensor;

/**
 * A list of layers registered as children under their indices, like {@code torch.nn.ModuleList}. It has no forward
 * pass of its own.
 *
 * @author Haifeng Li
 */
public class ModuleListLayer extends LayerBlock implements Iterable<Layer> {
    private final List<Layer> layers = new ArrayList<>();

    /**
     * Constructor.
     * @param layers the initial layers.
     */
    public ModuleListLayer(Layer... layers) {
        super("ModuleList");
        for (var layer : layers) {
            append(layer);
        }
    }

    /**
     * Appends a layer.
     * @param layer the layer.
     * @return this list.
     */
    public ModuleListLayer append(Layer layer) {
        add(Integer.toString(layers.size()), layer);
        layers.add(layer);
        return this;
    }

    /**
     * Returns a layer.
     * @param index the index.
     * @return the layer.
     */
    public Layer get(int index) {
        return layers.get(index);
    }

    /**
     * Returns the number of layers.
     * @return the number of layers.
     */
    public int size() {
        return layers.size();
    }

    @Override
    public java.util.Iterator<Layer> iterator() {
        return Collections.unmodifiableList(layers).iterator();
    }

    @Override
    public Tensor forward(Tensor input) {
        throw new UnsupportedOperationException("ModuleListLayer has no forward pass; call its layers");
    }
}
