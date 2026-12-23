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
package smile.deep;

import smile.deep.tensor.Tensor;
import smile.torch.FunctionOps;

/**
 * Automatic differentiation beyond {@code Tensor.backward()}, as {@code torch.autograd}.
 *
 * @author Haifeng Li
 */
public final class Autograd {
    private Autograd() {
    }

    /**
     * Returns the gradients of a scalar with respect to inputs, without accumulating them in
     * {@code grad()}, and frees the graph.
     * @param output the scalar.
     * @param inputs the inputs.
     * @return the gradients.
     */
    public static Tensor[] grad(Tensor output, Tensor... inputs) {
        return grad(new Tensor[] {output}, inputs, null, false, false, false);
    }

    /**
     * Returns the gradients of outputs with respect to inputs, without accumulating them in
     * {@code grad()}.
     * @param outputs the outputs.
     * @param inputs the inputs.
     * @param gradOutputs the gradients of the outputs, or null if they are scalars.
     * @param retainGraph whether to keep the graph for another pass.
     * @param createGraph whether to record the gradient computation, so that the gradients can be
     *                    differentiated again, as for a gradient penalty.
     * @param allowUnused whether an input that the outputs don't depend on gives a null gradient
     *                    rather than an error.
     * @return the gradient of every input.
     */
    public static Tensor[] grad(Tensor[] outputs, Tensor[] inputs, Tensor[] gradOutputs,
                                boolean retainGraph, boolean createGraph, boolean allowUnused) {
        if (gradOutputs != null && gradOutputs.length != outputs.length) {
            throw new IllegalArgumentException(gradOutputs.length + " gradients for "
                    + outputs.length + " outputs");
        }
        return FunctionOps.grad(outputs, inputs, gradOutputs, retainGraph, createGraph, allowUnused);
    }

    /**
     * Turns on anomaly detection, which makes backward fail with the name of the operator that
     * returned a NaN. It is slow and, unlike the gradient mode, applies to all threads.
     * <pre>{@code
     * try (var anomaly = Autograd.detectAnomaly(true)) {
     *     loss.backward();
     * }
     * }</pre>
     * @param checkNan whether a NaN gradient is an error.
     * @return the guard, which closing restores the previous setting.
     */
    public static Anomaly detectAnomaly(boolean checkNan) {
        int previous = FunctionOps.setAnomaly(true, checkNan);
        return new Anomaly(previous);
    }

    /** Restores the anomaly detection setting. */
    public static final class Anomaly implements AutoCloseable {
        private final int previous;
        private boolean closed;

        private Anomaly(int previous) {
            this.previous = previous;
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                FunctionOps.setAnomaly((previous & 1) != 0, (previous & 2) != 0);
            }
        }
    }
}
