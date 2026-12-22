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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import smile.deep.tensor.Tensor;

/**
 * Named layers registered as children, like {@code torch.nn.ModuleDict}. It has no forward pass of its own.
 *
 * @author Haifeng Li
 */
public class ModuleDictLayer extends LayerBlock {
    private final Map<String, Layer> layers = new LinkedHashMap<>();

    /** Constructor. */
    public ModuleDictLayer() {
        super("ModuleDict");
    }

    /**
     * Adds a layer.
     * @param name the unique name, without dots.
     * @param layer the layer.
     * @return this dictionary.
     */
    public ModuleDictLayer put(String name, Layer layer) {
        if (name.isEmpty() || name.contains(".")) {
            throw new IllegalArgumentException("Invalid layer name: '" + name + "'");
        }
        if (layers.containsKey(name)) {
            throw new IllegalArgumentException("Duplicate layer name: " + name);
        }
        add(name, layer);
        layers.put(name, layer);
        return this;
    }

    /**
     * Returns a layer.
     * @param name the name.
     * @return the layer, or null if there is none.
     */
    public Layer get(String name) {
        return layers.get(name);
    }

    /**
     * Returns the names in insertion order.
     * @return the names.
     */
    public Set<String> names() {
        return Collections.unmodifiableSet(layers.keySet());
    }

    @Override
    public Tensor forward(Tensor input) {
        throw new UnsupportedOperationException("ModuleDictLayer has no forward pass; call its layers");
    }
}
