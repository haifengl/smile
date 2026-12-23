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

import java.util.List;
import smile.deep.AutogradFunction;
import smile.deep.tensor.Tensor;

/**
 * Runs full backward hooks. The layer is wrapped in two identity functions, whose backward sees
 * the gradient of the output and of the input. An input without gradient, such as indices, has no
 * path back from the layer, so its hooks run with the gradient of the output.
 *
 * @author Haifeng Li
 */
final class BackwardProbe {
    private final Layer layer;
    private final List<BackwardHook> hooks;
    private Tensor gradOutput;

    private BackwardProbe(Layer layer, List<BackwardHook> hooks) {
        this.layer = layer;
        this.hooks = hooks;
    }

    static Tensor forward(Layer layer, Tensor input, List<BackwardHook> hooks) {
        BackwardProbe probe = new BackwardProbe(layer, hooks);
        boolean requiresGrad = input.getRequireGrad();
        if (requiresGrad) input = probe.new Input().apply(input)[0];
        Tensor output = layer.forward(input);
        // The dummy puts the function into the graph even if the output needs no gradient.
        try (Tensor dummy = Tensor.zeros(1).setRequireGrad(true)) {
            return probe.new Output(requiresGrad).apply(output, dummy)[0];
        }
    }

    /** Returns the replacement of the gradient of the input, or the gradient itself. */
    private Tensor run(Tensor gradInput, Tensor gradOutput) {
        for (BackwardHook hook : hooks) {
            Tensor replaced = hook.apply(layer, gradInput, gradOutput);
            if (replaced != null && gradInput != null) gradInput = replaced;
        }
        return gradInput;
    }

    private final class Input extends AutogradFunction {
        @Override
        protected Tensor[] forward(Context context, Tensor... inputs) {
            return new Tensor[] {inputs[0]};
        }

        @Override
        protected Tensor[] backward(Context context, Tensor... grads) {
            Tensor gradInput = run(grads[0], gradOutput);
            if (gradOutput != null) gradOutput.close();
            gradOutput = null;
            return new Tensor[] {gradInput};
        }
    }

    private final class Output extends AutogradFunction {
        private final boolean inputRequiresGrad;

        Output(boolean inputRequiresGrad) {
            this.inputRequiresGrad = inputRequiresGrad;
        }

        @Override
        protected Tensor[] forward(Context context, Tensor... inputs) {
            return new Tensor[] {inputs[0]};
        }

        @Override
        protected Tensor[] backward(Context context, Tensor... grads) {
            if (inputRequiresGrad) {
                gradOutput = grads[0].detach();
                gradOutput.detachFromScopes();
            } else {
                run(null, grads[0]);
            }
            return new Tensor[] {grads[0], null};
        }
    }
}
