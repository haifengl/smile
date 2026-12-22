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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import smile.deep.layer.*;
import smile.deep.tensor.Tensor;

/**
 * Helpers to build parameter groups.
 *
 * @author Haifeng Li
 */
public final class Parameters {
    /**
     * A parameter of a layer.
     *
     * @param name the dotted name.
     * @param tensor the parameter itself.
     * @param isNorm whether it belongs to a normalization layer.
     */
    public record NamedParameter(String name, Tensor tensor, boolean isNorm) {
        /**
         * Returns true if the parameter is a bias.
         * @return true if the parameter is a bias.
         */
        public boolean isBias() {
            return name.equals("bias") || name.endsWith(".bias");
        }
    }

    private Parameters() {
    }

    /**
     * Returns an identifier of the storage of a parameter, by which tied weights are recognized.
     * @param tensor the tensor.
     * @return the address of the data, or 0 if there is none.
     */
    public static long address(Tensor tensor) {
        return smile.torch.NamedTensors.dataAddress(tensor.handle());
    }

    /**
     * Returns the parameters of a layer and its descendants. Tied weights are listed once.
     * @param layer the layer.
     * @return the parameters.
     */
    public static List<NamedParameter> named(Layer layer) {
        Set<String> norms = new HashSet<>();
        layer.namedModules().forEach((path, module) -> {
            if (module instanceof BatchNorm1dLayer || module instanceof BatchNorm2dLayer
                    || module instanceof GroupNormLayer || module instanceof LayerNormLayer
                    || module instanceof RMSNormLayer) {
                module.namedParameters("", true).forEach((name, p) -> {
                    norms.add(path.isEmpty() ? name : path + "." + name);
                    p.close();
                });
            }
        });
        List<NamedParameter> parameters = new ArrayList<>();
        Set<Long> storage = new HashSet<>();
        layer.namedParameters().forEach((name, p) -> {
            long address = address(p);
            if (address == 0 || storage.add(address)) {
                parameters.add(new NamedParameter(name, p, norms.contains(name)));
            }
        });
        return parameters;
    }

    /**
     * Returns two groups: the weights with the given weight decay, and the biases and normalization parameters
     * without any.
     * @param layer the layer.
     * @param weightDecay the weight decay of the weights.
     * @return the groups, leaving out an empty one.
     */
    public static List<ParamGroup> noDecay(Layer layer, double weightDecay) {
        List<Tensor> decay = new ArrayList<>();
        List<Tensor> noDecay = new ArrayList<>();
        for (var p : named(layer)) {
            (p.isBias() || p.isNorm() ? noDecay : decay).add(p.tensor());
        }
        List<ParamGroup> groups = new ArrayList<>();
        if (!decay.isEmpty()) groups.add(new ParamGroup(decay).set("weight_decay", weightDecay));
        if (!noDecay.isEmpty()) groups.add(new ParamGroup(noDecay).set("weight_decay", 0));
        return groups;
    }
}
