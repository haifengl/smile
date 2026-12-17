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
package smile.deep.layer;

import java.lang.foreign.MemorySegment;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;

import static smile.torch.smile_torch_h.smile_module_free;
import static smile.torch.smile_torch_h.smile_tensor_free;

/**
 * A multi-layer gated recurrent unit (GRU) RNN layer applied to an input
 * sequence, mirroring PyTorch's {@code torch.nn.GRU}.
 *
 * <p>For each element {@code x_t} in the input sequence, each layer computes:
 * <pre>{@code
 * r_t = sigmoid(W_ir x_t + b_ir + W_hr h_(t-1) + b_hr)
 * z_t = sigmoid(W_iz x_t + b_iz + W_hz h_(t-1) + b_hz)
 * n_t = tanh(W_in x_t + b_in + r_t * (W_hn h_(t-1) + b_hn))
 * h_t = (1 - z_t) * n_t + z_t * h_(t-1)
 * }</pre>
 *
 * <p>Both batched 3D inputs ({@code (L, N, H_in)} when {@code batchFirst=false}
 * or {@code (N, L, H_in)} when {@code batchFirst=true}) and unbatched 2D inputs
 * ({@code (L, H_in)}, ignoring {@code batchFirst}) are supported.
 *
 * <p>Use {@link #forward(Tensor)} for drop-in composition inside
 * {@link SequentialBlock} (discarding {@code h_n} natively with zero leak),
 * {@link #forwardWithState(Tensor)} / {@link #forward(Tensor, Tensor)} when
 * the final hidden state {@code h_n} or an explicit initial state {@code h_0}
 * is required, or {@link #forward(PackedSequence)} /
 * {@link #forward(PackedSequence, Tensor)} for variable-length packed batches.
 *
 * @author Haifeng Li
 */
public class GRULayer extends ModuleLayer {
    private static final Logger logger = LoggerFactory.getLogger(GRULayer.class);

    /**
     * Output of a GRU forward pass containing both the sequence of hidden
     * features from the last layer and the final hidden state for every
     * layer and direction.
     *
     * @param output sequence output tensor:
     *               {@code (L, D * H_out)} unbatched,
     *               {@code (L, N, D * H_out)} when {@code batchFirst=false}, or
     *               {@code (N, L, D * H_out)} when {@code batchFirst=true}.
     * @param hidden final hidden state tensor {@code h_n}:
     *               {@code (D * numLayers, H_out)} unbatched, or
     *               {@code (D * numLayers, N, H_out)} batched.
     */
    public record Output(Tensor output, Tensor hidden) implements AutoCloseable {
        /**
         * Promotes both tensors from the current {@link smile.util.AutoScope}
         * to its parent scope.
         *
         * @return this output record.
         */
        public Output promoteToParent() {
            if (output != null) output.promoteToParent();
            if (hidden != null) hidden.promoteToParent();
            return this;
        }

        @Override
        public void close() {
            RuntimeException err = null;
            try {
                if (output != null) output.close();
            } catch (RuntimeException e) {
                err = e;
            }
            try {
                if (hidden != null) hidden.close();
            } catch (RuntimeException e) {
                if (err != null) {
                    err.addSuppressed(e);
                } else {
                    err = e;
                }
            }
            if (err != null) {
                throw err;
            }
        }
    }

    /**
     * Output of a packed GRU forward pass containing both the packed sequence
     * of last-layer hidden features and the final hidden state {@code h_n}
     * restored to original (unsorted) batch order.
     *
     * @param output packed sequence output whose {@link PackedSequence#data()}
     *               has shape {@code (sum(lengths), D * H_out)}.
     * @param hidden final hidden state tensor {@code h_n} of shape
     *               {@code (D * numLayers, N, H_out)}.
     */
    public record PackedOutput(PackedSequence output, Tensor hidden) implements AutoCloseable {
        /**
         * Promotes {@code hidden} from the current {@link smile.util.AutoScope}
         * to its parent scope ({@code output} is not tracked by tensor scopes
         * and already survives scope exit).
         *
         * @return this packed output record.
         */
        public PackedOutput promoteToParent() {
            if (hidden != null) {
                hidden.promoteToParent();
            }
            return this;
        }

        @Override
        public void close() {
            RuntimeException err = null;
            try {
                if (output != null) {
                    output.close();
                }
            } catch (RuntimeException e) {
                err = e;
            }
            try {
                if (hidden != null) {
                    hidden.close();
                }
            } catch (RuntimeException e) {
                if (err != null) {
                    err.addSuppressed(e);
                } else {
                    err = e;
                }
            }
            if (err != null) {
                throw err;
            }
        }
    }

    /**
     * Fluent configuration builder mirroring {@code torch.nn.GRU} parameters.
     */
    public static final class Options {
        private final int inputSize;
        private final int hiddenSize;
        private int numLayers = 1;
        private boolean bias = true;
        private boolean batchFirst = false;
        private double dropout = 0.0;
        private boolean bidirectional = false;
        private Device device;
        private ScalarType dtype;

        /**
         * Constructor.
         *
         * @param inputSize  the number of expected features in input {@code x}.
         * @param hiddenSize the number of features in hidden state {@code h}.
         */
        public Options(int inputSize, int hiddenSize) {
            this.inputSize = inputSize;
            this.hiddenSize = hiddenSize;
        }

        /**
         * Sets the number of stacked recurrent layers (default: 1).
         *
         * @param numLayers the number of recurrent layers.
         * @return this options object.
         */
        public Options numLayers(int numLayers) {
            this.numLayers = numLayers;
            return this;
        }

        /**
         * Sets whether to include learnable bias weights (default: {@code true}).
         *
         * @param bias {@code true} to include {@code bias_ih} and {@code bias_hh}.
         * @return this options object.
         */
        public Options bias(boolean bias) {
            this.bias = bias;
            return this;
        }

        /**
         * Sets whether input and output tensors use {@code (N, L, H)} layout
         * instead of {@code (L, N, H)} (default: {@code false}).
         * Note: applies only to batched 3D inputs/outputs, never to {@code h_0}/{@code h_n}.
         *
         * @param batchFirst {@code true} for batch-first layout.
         * @return this options object.
         */
        public Options batchFirst(boolean batchFirst) {
            this.batchFirst = batchFirst;
            return this;
        }

        /**
         * Sets the inter-layer dropout probability applied between stacked
         * GRU layers during training (default: 0.0).
         *
         * @param dropout dropout probability in {@code [0.0, 1.0]}.
         * @return this options object.
         */
        public Options dropout(double dropout) {
            this.dropout = dropout;
            return this;
        }

        /**
         * Sets whether the GRU is bidirectional (default: {@code false}).
         *
         * @param bidirectional {@code true} for a bidirectional GRU.
         * @return this options object.
         */
        public Options bidirectional(boolean bidirectional) {
            this.bidirectional = bidirectional;
            return this;
        }

        /**
         * Sets the initial compute device for the layer's parameters.
         *
         * @param device the target device, or {@code null} for default CPU.
         * @return this options object.
         */
        public Options device(Device device) {
            this.device = device;
            return this;
        }

        /**
         * Sets the initial floating-point data type for the layer's parameters.
         *
         * @param dtype the target scalar type, or {@code null} for default float32.
         * @return this options object.
         */
        public Options dtype(ScalarType dtype) {
            this.dtype = dtype;
            return this;
        }

        /**
         * Returns the input feature size.
         * @return the input feature size.
         */
        public int inputSize() {
            return inputSize;
        }

        /**
         * Returns the hidden state size.
         * @return the hidden state size.
         */
        public int hiddenSize() {
            return hiddenSize;
        }

        /**
         * Returns the number of stacked recurrent layers.
         * @return the number of stacked recurrent layers.
         */
        public int numLayers() {
            return numLayers;
        }

        /**
         * Returns whether learnable biases are enabled.
         * @return {@code true} if biases are enabled.
         */
        public boolean bias() {
            return bias;
        }

        /**
         * Returns whether batch-first layout is enabled.
         * @return {@code true} if input/output use {@code (N, L, H)} layout.
         */
        public boolean batchFirst() {
            return batchFirst;
        }

        /**
         * Returns the inter-layer dropout probability.
         * @return the dropout probability.
         */
        public double dropout() {
            return dropout;
        }

        /**
         * Returns whether the GRU is bidirectional.
         * @return {@code true} if bidirectional.
         */
        public boolean bidirectional() {
            return bidirectional;
        }

        /**
         * Returns the configured initial device, or {@code null} for default CPU.
         * @return the initial device, or {@code null}.
         */
        public Device device() {
            return device;
        }

        /**
         * Returns the configured initial data type, or {@code null} for default float32.
         * @return the initial data type, or {@code null}.
         */
        public ScalarType dtype() {
            return dtype;
        }

        void validate() {
            if (inputSize <= 0) {
                throw new IllegalArgumentException("inputSize must be positive: " + inputSize);
            }
            if (hiddenSize <= 0) {
                throw new IllegalArgumentException("hiddenSize must be positive: " + hiddenSize);
            }
            if (numLayers <= 0) {
                throw new IllegalArgumentException("numLayers must be positive: " + numLayers);
            }
            if (Double.isNaN(dropout) || dropout < 0.0 || dropout > 1.0) {
                throw new IllegalArgumentException("dropout must be in [0, 1], but got " + dropout);
            }
            if (dropout > 0.0 && numLayers == 1) {
                logger.warn("dropout option adds dropout after all but last recurrent layer, "
                        + "so non-zero dropout expects numLayers greater than 1, "
                        + "but got dropout={} and numLayers=1", dropout);
            }
        }
    }

    private final int inputSize;
    private final int hiddenSize;
    private final int numLayers;
    private final boolean bias;
    private final boolean batchFirst;
    private final double dropout;
    private final boolean bidirectional;

    /**
     * Creates a new fluent {@link Options} builder for configuring a {@link GRULayer}.
     *
     * @param inputSize  the number of expected features in input {@code x}.
     * @param hiddenSize the number of features in hidden state {@code h}.
     * @return a new {@link Options} instance.
     */
    public static Options options(int inputSize, int hiddenSize) {
        return new Options(inputSize, hiddenSize);
    }

    /**
     * Creates a single-layer unidirectional GRU with bias enabled and
     * {@code (L, N, H_in)} batch layout.
     *
     * @param inputSize  the number of expected features in input {@code x}.
     * @param hiddenSize the number of features in hidden state {@code h}.
     */
    public GRULayer(int inputSize, int hiddenSize) {
        this(options(inputSize, hiddenSize));
    }

    /**
     * Creates a multi-layer unidirectional GRU with bias enabled and
     * {@code (L, N, H_in)} batch layout.
     *
     * @param inputSize  the number of expected features in input {@code x}.
     * @param hiddenSize the number of features in hidden state {@code h}.
     * @param numLayers  the number of stacked recurrent layers.
     */
    public GRULayer(int inputSize, int hiddenSize, int numLayers) {
        this(options(inputSize, hiddenSize).numLayers(numLayers));
    }

    /**
     * Creates a GRU layer with explicit positional configuration.
     *
     * @param inputSize     the number of expected features in input {@code x}.
     * @param hiddenSize    the number of features in hidden state {@code h}.
     * @param numLayers     the number of stacked recurrent layers.
     * @param bias          if {@code false}, the layer does not use bias weights.
     * @param batchFirst    if {@code true}, input and output tensors are provided
     *                      as {@code (N, L, H)} instead of {@code (L, N, H)}.
     * @param dropout       inter-layer dropout probability in {@code [0.0, 1.0]}.
     * @param bidirectional if {@code true}, becomes a bidirectional GRU.
     */
    public GRULayer(int inputSize, int hiddenSize, int numLayers,
                    boolean bias, boolean batchFirst,
                    double dropout, boolean bidirectional) {
        this(options(inputSize, hiddenSize)
                .numLayers(numLayers)
                .bias(bias)
                .batchFirst(batchFirst)
                .dropout(dropout)
                .bidirectional(bidirectional));
    }

    /**
     * Creates a GRU layer from the given {@link Options}.
     *
     * @param options the GRU configuration options.
     */
    public GRULayer(Options options) {
        super(create(options));
        this.inputSize = options.inputSize();
        this.hiddenSize = options.hiddenSize();
        this.numLayers = options.numLayers();
        this.bias = options.bias();
        this.batchFirst = options.batchFirst();
        this.dropout = options.dropout();
        this.bidirectional = options.bidirectional();

        try {
            if (options.dtype() != null) {
                Device dev = options.device() != null ? options.device() : Device.CPU();
                to(dev, options.dtype());
            } else if (options.device() != null) {
                to(options.device());
            }
        } catch (RuntimeException | Error e) {
            close();
            throw e;
        }
    }

    private static Handles create(Options options) {
        Objects.requireNonNull(options, "options");
        options.validate();
        MemorySegment h = Native.gruCreate(
                options.inputSize(),
                options.hiddenSize(),
                options.numLayers(),
                options.bias(),
                options.batchFirst(),
                options.dropout(),
                options.bidirectional());
        MemorySegment m;
        try {
            m = Native.gruAsModule(h);
        } catch (RuntimeException | Error e) {
            Native.gruFree(h);
            throw e;
        }
        return new Handles(h, m, () -> {
            smile_module_free(m);
            Native.gruFree(h);
        });
    }

    /**
     * Returns the number of expected features in input {@code x}.
     * @return the input feature size.
     */
    public int inputSize() {
        return inputSize;
    }

    /**
     * Returns the number of features in hidden state {@code h}.
     * @return the hidden state size.
     */
    public int hiddenSize() {
        return hiddenSize;
    }

    /**
     * Returns the number of stacked recurrent layers.
     * @return the number of stacked recurrent layers.
     */
    public int numLayers() {
        return numLayers;
    }

    /**
     * Returns {@code true} if this layer includes learnable bias weights.
     * @return {@code true} if biases are enabled.
     */
    public boolean hasBias() {
        return bias;
    }

    /**
     * Returns {@code true} if input and output tensors use {@code (N, L, H)} layout.
     * @return {@code true} if batch-first layout is enabled.
     */
    public boolean isBatchFirst() {
        return batchFirst;
    }

    /**
     * Returns the inter-layer dropout probability.
     * @return the dropout probability.
     */
    public double dropout() {
        return dropout;
    }

    /**
     * Returns {@code true} if this GRU is bidirectional.
     * @return {@code true} if bidirectional.
     */
    public boolean isBidirectional() {
        return bidirectional;
    }

    /**
     * Returns the number of directions ({@code 2} if bidirectional, else {@code 1}).
     * @return {@code 2} if bidirectional, else {@code 1}.
     */
    public int numDirections() {
        return bidirectional ? 2 : 1;
    }

    @Override
    public boolean isTraining() {
        ensureOpen();
        return super.isTraining();
    }

    @Override
    public void train() {
        ensureOpen();
        super.train();
    }

    @Override
    public void eval() {
        ensureOpen();
        super.eval();
    }

    @Override
    public GRULayer to(Device device) {
        ensureOpen();
        super.to(device);
        return this;
    }

    @Override
    public GRULayer to(Device device, ScalarType dtype) {
        ensureOpen();
        super.to(device, dtype);
        return this;
    }

    /**
     * Forward pass with zero initial hidden state, returning only the sequence
     * output tensor and discarding {@code h_n} natively without allocating a
     * Java {@link Tensor}. Ideal for {@link SequentialBlock} composition.
     *
     * @param input the 2D unbatched {@code (L, H_in)} or 3D batched input sequence.
     * @return the sequence output tensor.
     */
    @Override
    public Tensor forward(Tensor input) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        return Native.gruForward(handle, input);
    }

    /**
     * Forward pass with zero initial hidden state, returning both the sequence
     * output and final hidden state {@code h_n}.
     *
     * @param input the 2D unbatched {@code (L, H_in)} or 3D batched input sequence.
     * @return an {@link AutoCloseable} {@link Output} containing {@code (output, hidden)}.
     */
    public Output forwardWithState(Tensor input) {
        return forward(input, null);
    }

    /**
     * Forward pass with an optional initial hidden state {@code h_0} (pass
     * {@code null} for zeros), returning both the sequence output and final
     * hidden state {@code h_n}.
     *
     * @param input the 2D unbatched {@code (L, H_in)} or 3D batched input sequence.
     * @param h0    optional initial hidden state {@code (D * numLayers, H_out)}
     *              for 2D input or {@code (D * numLayers, N, H_out)} for 3D input;
     *              may be {@code null} to initialize with zeros.
     * @return an {@link AutoCloseable} {@link Output} containing {@code (output, hidden)}.
     */
    public Output forward(Tensor input, Tensor h0) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        Tensor[] pair = Native.gruForwardWithState(handle, input, h0);
        return new Output(pair[0], pair[1]);
    }

    /**
     * Forward pass on a variable-length {@link PackedSequence} with zero
     * initial hidden state.
     *
     * @param input the packed sequence input whose data has shape {@code (sum(lengths), H_in)}.
     * @return an {@link AutoCloseable} {@link PackedOutput} containing {@code (output, hidden)}.
     */
    public PackedOutput forward(PackedSequence input) {
        return forward(input, null);
    }

    /**
     * Forward pass on a variable-length {@link PackedSequence} with an optional
     * initial hidden state {@code h_0} (pass {@code null} for zeros).
     *
     * @param input the packed sequence input whose data has shape {@code (sum(lengths), H_in)}.
     * @param h0    optional 3D initial hidden state {@code (D * numLayers, N, H_out)},
     *              ordered according to the original (unsorted) batch; may be {@code null}.
     * @return an {@link AutoCloseable} {@link PackedOutput} containing {@code (output, hidden)}.
     */
    public PackedOutput forward(PackedSequence input, Tensor h0) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        MemorySegment[] handles = Native.gruForwardPacked(handle, input.handle(), h0);
        PackedSequence outPs = null;
        Tensor hn = null;
        try {
            outPs = new PackedSequence(handles[0]);
            hn = new Tensor(handles[1]);
            return new PackedOutput(outPs, hn);
        } catch (RuntimeException | Error e) {
            if (outPs != null) {
                outPs.close();
            } else {
                Native.packedSequenceFree(handles[0]);
            }
            if (hn != null) {
                hn.close();
            } else {
                smile_tensor_free(handles[1]);
            }
            throw e;
        }
    }

    /**
     * Compacts parameter tensors into a flat contiguous memory buffer for
     * cuDNN fast-path execution on GPU. Safe to call on CPU as well.
     */
    public void flattenParameters() {
        ensureOpen();
        Native.gruFlattenParameters(handle);
    }

    /**
     * Loads parameters from a PyTorch-compatible state dictionary whose keys
     * follow {@code weight_ih_l{k}[_reverse]}, {@code weight_hh_l{k}[_reverse]},
     * {@code bias_ih_l{k}[_reverse]}, and {@code bias_hh_l{k}[_reverse]}, and
     * re-flattens parameters for cuDNN fast-path safety.
     *
     * @param stateDict map from parameter name to tensor.
     * @param strict    when {@code true}, every module parameter must be present
     *                  and every state-dict key must match a module parameter.
     */
    public void loadStateDict(Map<String, Tensor> stateDict, boolean strict) {
        ensureOpen();
        Objects.requireNonNull(stateDict, "stateDict");
        Native.loadStateDict(module, stateDict, strict);
        flattenParameters();
    }

    /**
     * Returns an alias to the named learnable parameter tensor (sharing
     * underlying storage with this layer; do not close this layer while using
     * the returned tensor), or {@code null} if no parameter with that name exists.
     *
     * @param name the parameter name (e.g. {@code "weight_ih_l0"}).
     * @return the parameter tensor alias, or {@code null} if absent.
     */
    public Tensor parameter(String name) {
        ensureOpen();
        return Native.moduleParameter(module, name);
    }

    /**
     * Returns the input-hidden weights {@code weight_ih_l{layer}} for the forward direction.
     *
     * @param layer the zero-based layer index {@code [0, numLayers)}.
     * @return the weight tensor alias of shape {@code (3 * hiddenSize, inputDim)}.
     */
    public Tensor weightIh(int layer) {
        return weightIh(layer, false);
    }

    /**
     * Returns the input-hidden weights {@code weight_ih_l{layer}[_reverse]}.
     *
     * @param layer   the zero-based layer index {@code [0, numLayers)}.
     * @param reverse {@code true} for the reverse direction of a bidirectional GRU.
     * @return the weight tensor alias of shape {@code (3 * hiddenSize, inputDim)}.
     */
    public Tensor weightIh(int layer, boolean reverse) {
        return parameter(paramName("weight_ih", layer, reverse));
    }

    /**
     * Returns the hidden-hidden weights {@code weight_hh_l{layer}} for the forward direction.
     *
     * @param layer the zero-based layer index {@code [0, numLayers)}.
     * @return the weight tensor alias of shape {@code (3 * hiddenSize, hiddenSize)}.
     */
    public Tensor weightHh(int layer) {
        return weightHh(layer, false);
    }

    /**
     * Returns the hidden-hidden weights {@code weight_hh_l{layer}[_reverse]}.
     *
     * @param layer   the zero-based layer index {@code [0, numLayers)}.
     * @param reverse {@code true} for the reverse direction of a bidirectional GRU.
     * @return the weight tensor alias of shape {@code (3 * hiddenSize, hiddenSize)}.
     */
    public Tensor weightHh(int layer, boolean reverse) {
        return parameter(paramName("weight_hh", layer, reverse));
    }

    /**
     * Returns the input-hidden bias {@code bias_ih_l{layer}} for the forward direction,
     * or {@code null} if {@link #hasBias()} is {@code false}.
     *
     * @param layer the zero-based layer index {@code [0, numLayers)}.
     * @return the bias tensor alias of shape {@code (3 * hiddenSize)}, or {@code null}.
     */
    public Tensor biasIh(int layer) {
        return biasIh(layer, false);
    }

    /**
     * Returns the input-hidden bias {@code bias_ih_l{layer}[_reverse]},
     * or {@code null} if {@link #hasBias()} is {@code false}.
     *
     * @param layer   the zero-based layer index {@code [0, numLayers)}.
     * @param reverse {@code true} for the reverse direction of a bidirectional GRU.
     * @return the bias tensor alias of shape {@code (3 * hiddenSize)}, or {@code null}.
     */
    public Tensor biasIh(int layer, boolean reverse) {
        String key = paramName("bias_ih", layer, reverse);
        return bias ? parameter(key) : null;
    }

    /**
     * Returns the hidden-hidden bias {@code bias_hh_l{layer}} for the forward direction,
     * or {@code null} if {@link #hasBias()} is {@code false}.
     *
     * @param layer the zero-based layer index {@code [0, numLayers)}.
     * @return the bias tensor alias of shape {@code (3 * hiddenSize)}, or {@code null}.
     */
    public Tensor biasHh(int layer) {
        return biasHh(layer, false);
    }

    /**
     * Returns the hidden-hidden bias {@code bias_hh_l{layer}[_reverse]},
     * or {@code null} if {@link #hasBias()} is {@code false}.
     *
     * @param layer   the zero-based layer index {@code [0, numLayers)}.
     * @param reverse {@code true} for the reverse direction of a bidirectional GRU.
     * @return the bias tensor alias of shape {@code (3 * hiddenSize)}, or {@code null}.
     */
    public Tensor biasHh(int layer, boolean reverse) {
        String key = paramName("bias_hh", layer, reverse);
        return bias ? parameter(key) : null;
    }

    private String paramName(String prefix, int layer, boolean reverse) {
        ensureOpen();
        if (layer < 0 || layer >= numLayers) {
            throw new IllegalArgumentException(
                    "layer index must be in [0, " + numLayers + "), got " + layer);
        }
        if (reverse && !bidirectional) {
            throw new IllegalArgumentException(
                    "reverse direction requested on unidirectional GRULayer");
        }
        return reverse ? prefix + "_l" + layer + "_reverse" : prefix + "_l" + layer;
    }
}
