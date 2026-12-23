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

import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import smile.deep.amp.Autocast;
import smile.deep.layer.Layer;
import smile.deep.tensor.Device;
import smile.deep.tensor.DeviceType;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.AutocastOps;
import smile.torch.FunctionOps;

/**
 * Activation checkpointing, as the reentrant {@code torch.utils.checkpoint}: the forward pass
 * keeps only the inputs of a segment, and backward computes the segment again to get its
 * activations. The random state is restored for the second computation, so that dropout drops
 * the same elements, and so is autocast.
 *
 * <p>It works with {@code backward()} only: {@code Autograd.grad} and {@code createGraph}
 * fail. The function runs twice, so it should have no side effects: batch normalization in
 * training mode updates its running statistics twice.
 *
 * @author Haifeng Li
 */
public final class Checkpoint {
    private Checkpoint() {
    }

    /**
     * Runs a function without keeping its activations.
     * @param function the function of the inputs.
     * @param inputs the inputs.
     * @return the output.
     */
    public static Tensor run(Function<Tensor[], Tensor> function, Tensor... inputs) {
        // The dummy puts the node into the graph even if no input requires a gradient,
        // as for the first segment of a model, whose parameters would get none.
        try (Tensor dummy = Tensor.zeros(1).setRequireGrad(true)) {
            Tensor[] arguments = Arrays.copyOf(inputs, inputs.length + 1);
            arguments[inputs.length] = dummy;
            return new Segment(function, inputs).apply(arguments)[0];
        }
    }

    /**
     * Runs layers in checkpointed segments. As in PyTorch, the last segment isn't checkpointed,
     * since its activations are needed right away.
     * @param layers the layers.
     * @param segments the number of segments.
     * @param input the input.
     * @return the output.
     */
    public static Tensor sequential(List<? extends Layer> layers, int segments, Tensor input) {
        if (segments < 1 || segments > layers.size()) {
            throw new IllegalArgumentException("Invalid number of segments: " + segments);
        }
        int size = layers.size() / segments;
        int start = 0;
        Tensor x = input;
        for (int i = 0; i < segments - 1; i++, start += size) {
            x = run(chain(layers.subList(start, start + size)), x);
        }
        return chain(layers.subList(start, layers.size())).apply(new Tensor[] {x});
    }

    private static Function<Tensor[], Tensor> chain(List<? extends Layer> layers) {
        return inputs -> {
            Tensor x = inputs[0];
            for (Layer layer : layers) {
                x = layer.apply(x);
            }
            return x;
        };
    }

    /** The random state of the CPU and, if used, of a CUDA device. */
    private record Rng(byte[] cpu, Device device, byte[] cuda) {
        static Rng capture(Device cuda) {
            return new Rng(Torch.rngState(Device.CPU()), cuda,
                    cuda == null ? null : Torch.rngState(cuda));
        }

        void restore() {
            Torch.setRngState(Device.CPU(), cpu);
            if (device != null) Torch.setRngState(device, cuda);
        }
    }

    private static final class Segment extends AutogradFunction {
        private final Function<Tensor[], Tensor> function;
        private final boolean[] requiresGrad;
        private Device cuda;
        private Rng rng;
        private final int[] autocast = new int[2];

        Segment(Function<Tensor[], Tensor> function, Tensor[] inputs) {
            this.function = function;
            this.requiresGrad = new boolean[inputs.length];
            for (int i = 0; i < inputs.length; i++) {
                requiresGrad[i] = inputs[i].getRequireGrad();
            }
        }

        @Override
        protected Tensor[] forward(Context context, Tensor... arguments) {
            Tensor[] inputs = Arrays.copyOf(arguments, requiresGrad.length);
            for (Tensor input : inputs) {
                if (input.device().isCUDA()) cuda = input.device();
            }
            rng = Rng.capture(cuda);
            autocast[0] = AutocastOps.dtype(DeviceType.CPU.code());
            autocast[1] = cuda == null ? -1 : AutocastOps.dtype(DeviceType.CUDA.code());
            context.saveForBackward(inputs);
            return new Tensor[] {function.apply(inputs)};
        }

        @Override
        protected Tensor[] backward(Context context, Tensor... grads) {
            if (!FunctionOps.isCheckpointValid()) {
                throw new IllegalStateException("Checkpoint works with backward(), not Autograd.grad()");
            }
            boolean createGraph = FunctionOps.setGradEnabled(true);
            if (createGraph) {
                throw new IllegalStateException("Checkpoint doesn't support createGraph");
            }

            Rng current = Rng.capture(cuda);
            Autocast cpuCast = null;
            Autocast cudaCast = null;
            try {
                Tensor[] saved = context.saved();
                Tensor[] inputs = new Tensor[saved.length];
                for (int i = 0; i < saved.length; i++) {
                    inputs[i] = saved[i].detach();
                    if (requiresGrad[i]) inputs[i].setRequireGrad(true);
                }
                rng.restore();
                cpuCast = cast(DeviceType.CPU, autocast[0]);
                cudaCast = cast(DeviceType.CUDA, autocast[1]);
                Tensor output = function.apply(inputs);
                if (output.getRequireGrad()) {
                    output.backward(grads[0], false, false);
                }
                Tensor[] result = new Tensor[saved.length + 1];
                for (int i = 0; i < saved.length; i++) {
                    if (requiresGrad[i]) result[i] = inputs[i].grad().orElse(null);
                }
                return result;
            } finally {
                if (cudaCast != null) cudaCast.close();
                if (cpuCast != null) cpuCast.close();
                current.restore();
                FunctionOps.setGradEnabled(false);
            }
        }

        private static Autocast cast(DeviceType type, int dtype) {
            if (dtype < 0) return null;
            for (ScalarType scalar : ScalarType.values()) {
                if (scalar.code() == dtype) return Autocast.enable(type, scalar);
            }
            throw new IllegalStateException("Unknown autocast dtype: " + dtype);
        }
    }
}
