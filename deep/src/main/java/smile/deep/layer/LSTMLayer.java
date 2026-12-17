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
 * A multi-layer long short-term memory (LSTM) RNN layer applied to an input
 * sequence, mirroring PyTorch's {@code torch.nn.LSTM}.
 *
 * <p>For each element {@code x_t} in the input sequence, each layer computes:
 * <pre>{@code
 * i_t = sigmoid(W_ii x_t + b_ii + W_hi h_(t-1) + b_hi)
 * f_t = sigmoid(W_if x_t + b_if + W_hf h_(t-1) + b_hf)
 * g_t = tanh(W_ig x_t + b_ig + W_hg h_(t-1) + b_hg)
 * o_t = sigmoid(W_io x_t + b_io + W_ho h_(t-1) + b_ho)
 * c_t = f_t * c_(t-1) + i_t * g_t
 * h_t = o_t * tanh(c_t)
 * }</pre>
 * When {@code projSize > 0}, {@code h_t} is additionally projected via
 * {@code h_t = W_hr h_t} so that {@code H_out = projSize} while the cell state
 * retains size {@code H_cell = hiddenSize}.
 *
 * <p>Both batched 3D inputs ({@code (L, N, H_in)} when {@code batchFirst=false}
 * or {@code (N, L, H_in)} when {@code batchFirst=true}) and unbatched 2D inputs
 * ({@code (L, H_in)}, ignoring {@code batchFirst}) are supported, as well as
 * variable-length {@link PackedSequence} batches.
 *
 * @author Haifeng Li
 */
public class LSTMLayer extends ModuleLayer {
    private static final Logger logger = LoggerFactory.getLogger(LSTMLayer.class);

    /**
     * Recurrent state pair {@code (hidden, cell)} for an {@link LSTMLayer}.
     *
     * @param hidden hidden state tensor {@code h}:
     *               {@code (D * numLayers, H_out)} unbatched or
     *               {@code (D * numLayers, N, H_out)} batched.
     * @param cell   cell state tensor {@code c}:
     *               {@code (D * numLayers, H_cell)} unbatched or
     *               {@code (D * numLayers, N, H_cell)} batched.
     */
    public record State(Tensor hidden, Tensor cell) implements AutoCloseable {
        /**
         * Promotes both state tensors from the current {@link smile.util.AutoScope}
         * to its parent scope.
         *
         * @return this state record.
         */
        public State promoteToParent() {
            if (hidden != null) hidden.promoteToParent();
            if (cell != null) cell.promoteToParent();
            return this;
        }

        @Override
        public void close() {
            closeAll(hidden, cell);
        }
    }

    /**
     * Output of an LSTM forward pass containing the last-layer sequence features
     * and the final {@code (hidden, cell)} states for every layer and direction.
     *
     * @param output sequence output tensor:
     *               {@code (L, D * H_out)} unbatched,
     *               {@code (L, N, D * H_out)} when {@code batchFirst=false}, or
     *               {@code (N, L, D * H_out)} when {@code batchFirst=true}.
     * @param hidden final hidden state tensor {@code h_n}.
     * @param cell   final cell state tensor {@code c_n}.
     */
    public record Output(Tensor output, Tensor hidden, Tensor cell) implements AutoCloseable {
        /**
         * Returns a non-owning view of the final {@code (hidden, cell)} state pair.
         *
         * @return a {@link State} referencing {@code hidden} and {@code cell}.
         */
        public State state() {
            return new State(hidden, cell);
        }

        /**
         * Promotes all three tensors from the current {@link smile.util.AutoScope}
         * to its parent scope.
         *
         * @return this output record.
         */
        public Output promoteToParent() {
            if (output != null) output.promoteToParent();
            if (hidden != null) hidden.promoteToParent();
            if (cell != null) cell.promoteToParent();
            return this;
        }

        @Override
        public void close() {
            closeAll(output, hidden, cell);
        }
    }

    /**
     * Output of a packed LSTM forward pass containing the packed sequence of
     * last-layer hidden features and the final {@code (hidden, cell)} states
     * restored to original (unsorted) batch order.
     *
     * @param output packed sequence output whose {@link PackedSequence#data()}
     *               has shape {@code (sum(lengths), D * H_out)}.
     * @param hidden final hidden state tensor {@code h_n} of shape
     *               {@code (D * numLayers, N, H_out)}.
     * @param cell   final cell state tensor {@code c_n} of shape
     *               {@code (D * numLayers, N, H_cell)}.
     */
    public record PackedOutput(PackedSequence output, Tensor hidden, Tensor cell) implements AutoCloseable {
        /**
         * Returns a non-owning view of the final {@code (hidden, cell)} state pair.
         *
         * @return a {@link State} referencing {@code hidden} and {@code cell}.
         */
        public State state() {
            return new State(hidden, cell);
        }

        /**
         * Promotes {@code hidden} and {@code cell} from the current
         * {@link smile.util.AutoScope} to its parent scope.
         *
         * @return this packed output record.
         */
        public PackedOutput promoteToParent() {
            if (hidden != null) hidden.promoteToParent();
            if (cell != null) cell.promoteToParent();
            return this;
        }

        @Override
        public void close() {
            closeAll(output, hidden, cell);
        }
    }

    /**
     * Fluent configuration builder mirroring {@code torch.nn.LSTM} parameters.
     */
    public static final class Options {
        private final int inputSize;
        private final int hiddenSize;
        private int numLayers = 1;
        private boolean bias = true;
        private boolean batchFirst = false;
        private double dropout = 0.0;
        private boolean bidirectional = false;
        private int projSize = 0;
        private Device device;
        private ScalarType dtype;

        /**
         * Constructor.
         *
         * @param inputSize  the number of expected features in input {@code x}.
         * @param hiddenSize the number of features in cell state {@code c}.
         */
        public Options(int inputSize, int hiddenSize) {
            this.inputSize = inputSize;
            this.hiddenSize = hiddenSize;
        }

        /** Sets the number of stacked recurrent layers (default: 1).
         *  @param numLayers number of stacked layers ({@code > 0}).
         *  @return this options object. */
        public Options numLayers(int numLayers) {
            this.numLayers = numLayers;
            return this;
        }

        /** Sets whether to include learnable bias weights (default: {@code true}).
         *  @param bias {@code true} to include {@code bias_ih} and {@code bias_hh}.
         *  @return this options object. */
        public Options bias(boolean bias) {
            this.bias = bias;
            return this;
        }

        /** Sets whether input and output tensors use {@code (N, L, H)} layout (default: {@code false}).
         *  @param batchFirst {@code true} for batch-first layout.
         *  @return this options object. */
        public Options batchFirst(boolean batchFirst) {
            this.batchFirst = batchFirst;
            return this;
        }

        /** Sets inter-layer dropout probability in {@code [0, 1]} (default: 0.0).
         *  @param dropout dropout probability.
         *  @return this options object. */
        public Options dropout(double dropout) {
            this.dropout = dropout;
            return this;
        }

        /** Sets whether the LSTM is bidirectional (default: {@code false}).
         *  @param bidirectional {@code true} for bidirectional LSTM.
         *  @return this options object. */
        public Options bidirectional(boolean bidirectional) {
            this.bidirectional = bidirectional;
            return this;
        }

        /** Sets the recurrent projection size (default: 0, disabled). If positive,
         *  must satisfy {@code 0 < projSize < hiddenSize}.
         *  @param projSize the projection size.
         *  @return this options object. */
        public Options projSize(int projSize) {
            this.projSize = projSize;
            return this;
        }

        /** Sets the initial compute device for parameters.
         *  @param device the target device, or {@code null} for default CPU.
         *  @return this options object. */
        public Options device(Device device) {
            this.device = device;
            return this;
        }

        /** Sets the initial floating-point data type for parameters.
         *  @param dtype the target scalar type, or {@code null} for default float32.
         *  @return this options object. */
        public Options dtype(ScalarType dtype) {
            this.dtype = dtype;
            return this;
        }

        /**
         * Returns the input feature size.
         * @return the input feature size.
         */
        public int inputSize() { return inputSize; }

        /**
         * Returns the hidden/cell state size.
         * @return the hidden/cell state size.
         */
        public int hiddenSize() { return hiddenSize; }

        /**
         * Returns the number of stacked layers.
         * @return the number of stacked layers.
         */
        public int numLayers() { return numLayers; }

        /**
         * Returns whether biases are enabled.
         * @return {@code true} if biases are enabled.
         */
        public boolean bias() { return bias; }

        /**
         * Returns whether batch-first layout is enabled.
         * @return {@code true} if batch-first.
         */
        public boolean batchFirst() { return batchFirst; }

        /**
         * Returns the inter-layer dropout probability.
         * @return the dropout probability.
         */
        public double dropout() { return dropout; }

        /**
         * Returns whether the LSTM is bidirectional.
         * @return {@code true} if bidirectional.
         */
        public boolean bidirectional() { return bidirectional; }

        /**
         * Returns the projection size (0 if disabled).
         * @return the projection size.
         */
        public int projSize() { return projSize; }

        /**
         * Returns the configured initial device.
         * @return the device, or {@code null}.
         */
        public Device device() { return device; }

        /**
         * Returns the configured initial dtype.
         * @return the dtype, or {@code null}.
         */
        public ScalarType dtype() { return dtype; }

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
            if (projSize < 0 || (projSize > 0 && projSize >= hiddenSize)) {
                throw new IllegalArgumentException(
                        "projSize must be 0 or satisfy 0 < projSize < hiddenSize (" + hiddenSize + "), got " + projSize);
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
    private final int projSize;

    /**
     * Creates a new fluent {@link Options} builder for configuring an {@link LSTMLayer}.
     *
     * @param inputSize  the number of expected features in input {@code x}.
     * @param hiddenSize the number of features in cell state {@code c}.
     * @return a new {@link Options} instance.
     */
    public static Options options(int inputSize, int hiddenSize) {
        return new Options(inputSize, hiddenSize);
    }

    /**
     * Creates a single-layer unidirectional LSTM with bias enabled and {@code (L, N, H_in)} layout.
     *
     * @param inputSize  the number of expected features in input {@code x}.
     * @param hiddenSize the number of features in hidden/cell state.
     */
    public LSTMLayer(int inputSize, int hiddenSize) {
        this(options(inputSize, hiddenSize));
    }

    /**
     * Creates a multi-layer unidirectional LSTM with bias enabled and {@code (L, N, H_in)} layout.
     *
     * @param inputSize  the number of expected features in input {@code x}.
     * @param hiddenSize the number of features in hidden/cell state.
     * @param numLayers  the number of stacked recurrent layers.
     */
    public LSTMLayer(int inputSize, int hiddenSize, int numLayers) {
        this(options(inputSize, hiddenSize).numLayers(numLayers));
    }

    /**
     * Creates an LSTM layer with explicit positional configuration.
     *
     * @param inputSize     the number of expected features in input {@code x}.
     * @param hiddenSize    the number of features in cell state {@code c}.
     * @param numLayers     the number of stacked recurrent layers.
     * @param bias          if {@code false}, omits bias weights.
     * @param batchFirst    if {@code true}, uses {@code (N, L, H)} layout.
     * @param dropout       inter-layer dropout probability in {@code [0, 1]}.
     * @param bidirectional if {@code true}, becomes a bidirectional LSTM.
     * @param projSize      projection size ({@code 0} to disable, or {@code 0 < projSize < hiddenSize}).
     */
    public LSTMLayer(int inputSize, int hiddenSize, int numLayers, boolean bias,
                     boolean batchFirst, double dropout, boolean bidirectional, int projSize) {
        this(options(inputSize, hiddenSize)
                .numLayers(numLayers)
                .bias(bias)
                .batchFirst(batchFirst)
                .dropout(dropout)
                .bidirectional(bidirectional)
                .projSize(projSize));
    }

    /**
     * Creates an LSTM layer from the given {@link Options}.
     *
     * @param options the LSTM configuration options.
     */
    public LSTMLayer(Options options) {
        super(create(options));
        this.inputSize = options.inputSize();
        this.hiddenSize = options.hiddenSize();
        this.numLayers = options.numLayers();
        this.bias = options.bias();
        this.batchFirst = options.batchFirst();
        this.dropout = options.dropout();
        this.bidirectional = options.bidirectional();
        this.projSize = options.projSize();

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
        MemorySegment h = Native.lstmCreate(
                options.inputSize(),
                options.hiddenSize(),
                options.numLayers(),
                options.bias(),
                options.batchFirst(),
                options.dropout(),
                options.bidirectional(),
                options.projSize());
        MemorySegment m;
        try {
            m = Native.lstmAsModule(h);
        } catch (RuntimeException | Error e) {
            Native.lstmFree(h);
            throw e;
        }
        return new Handles(h, m, () -> {
            smile_module_free(m);
            Native.lstmFree(h);
        });
    }

    /**
     * Returns the input feature size.
     * @return the input feature size.
     */
    public int inputSize() { return inputSize; }

    /**
     * Returns the cell state hidden size.
     * @return the cell state hidden size.
     */
    public int hiddenSize() { return hiddenSize; }

    /**
     * Returns the number of stacked recurrent layers.
     * @return the number of stacked layers.
     */
    public int numLayers() { return numLayers; }

    /**
     * Returns the recurrent projection size (0 if disabled).
     * @return the projection size.
     */
    public int projSize() { return projSize; }

    /**
     * Returns the per-direction output hidden size ({@code projSize > 0 ? projSize : hiddenSize}).
     * @return the per-direction output hidden size.
     */
    public int outputSize() { return projSize > 0 ? projSize : hiddenSize; }

    /**
     * Returns {@code true} if bias weights are enabled.
     * @return {@code true} if biases are enabled.
     */
    public boolean hasBias() { return bias; }

    /**
     * Returns {@code true} if batch-first layout is enabled.
     * @return {@code true} if batch-first.
     */
    public boolean isBatchFirst() { return batchFirst; }

    /**
     * Returns the inter-layer dropout probability.
     * @return the dropout probability.
     */
    public double dropout() { return dropout; }

    /**
     * Returns {@code true} if this LSTM is bidirectional.
     * @return {@code true} if bidirectional.
     */
    public boolean isBidirectional() { return bidirectional; }

    /**
     * Returns the number of directions ({@code 2} if bidirectional, else {@code 1}).
     * @return {@code 2} if bidirectional, else {@code 1}.
     */
    public int numDirections() { return bidirectional ? 2 : 1; }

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
    public LSTMLayer to(Device device) {
        ensureOpen();
        super.to(device);
        return this;
    }

    @Override
    public LSTMLayer to(Device device, ScalarType dtype) {
        ensureOpen();
        super.to(device, dtype);
        return this;
    }

    /**
     * Forward pass with zero initial state, returning only the sequence output
     * tensor and discarding {@code (h_n, c_n)} natively. Ideal for
     * {@link SequentialBlock} composition.
     *
     * @param input the 2D unbatched {@code (L, H_in)} or 3D batched input sequence.
     * @return the sequence output tensor.
     */
    @Override
    public Tensor forward(Tensor input) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        return Native.lstmForward(handle, input);
    }

    /**
     * Forward pass with zero initial state, returning the sequence output and
     * final {@code (h_n, c_n)} states.
     *
     * @param input the 2D unbatched or 3D batched input sequence.
     * @return an {@link AutoCloseable} {@link Output}.
     */
    public Output forwardWithState(Tensor input) {
        return forward(input, null, null);
    }

    /**
     * Forward pass with an optional initial {@link State} (pass {@code null} for zeros).
     *
     * @param input        the 2D unbatched or 3D batched input sequence.
     * @param initialState optional initial {@code (h_0, c_0)} state; may be {@code null}.
     * @return an {@link AutoCloseable} {@link Output}.
     */
    public Output forward(Tensor input, State initialState) {
        if (initialState == null) {
            return forward(input, null, null);
        }
        return forward(input, initialState.hidden(), initialState.cell());
    }

    /**
     * Forward pass with optional initial hidden and cell states {@code (h0, c0)}.
     * Both {@code h0} and {@code c0} must either be {@code null} or both be non-null.
     *
     * @param input the 2D unbatched or 3D batched input sequence.
     * @param h0    optional initial hidden state {@code h_0}.
     * @param c0    optional initial cell state {@code c_0}.
     * @return an {@link AutoCloseable} {@link Output}.
     */
    public Output forward(Tensor input, Tensor h0, Tensor c0) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        Tensor[] triple = Native.lstmForwardWithState(handle, input, h0, c0);
        return new Output(triple[0], triple[1], triple[2]);
    }

    /**
     * Forward pass on a variable-length {@link PackedSequence} with zero initial state.
     *
     * @param input the packed sequence input.
     * @return an {@link AutoCloseable} {@link PackedOutput}.
     */
    public PackedOutput forward(PackedSequence input) {
        return forward(input, null, null);
    }

    /**
     * Forward pass on a variable-length {@link PackedSequence} with an optional initial {@link State}.
     *
     * @param input        the packed sequence input.
     * @param initialState optional initial {@code (h_0, c_0)} state; may be {@code null}.
     * @return an {@link AutoCloseable} {@link PackedOutput}.
     */
    public PackedOutput forward(PackedSequence input, State initialState) {
        if (initialState == null) {
            return forward(input, null, null);
        }
        return forward(input, initialState.hidden(), initialState.cell());
    }

    /**
     * Forward pass on a variable-length {@link PackedSequence} with optional {@code (h0, c0)}.
     *
     * @param input the packed sequence input.
     * @param h0    optional 3D initial hidden state {@code h_0}.
     * @param c0    optional 3D initial cell state {@code c_0}.
     * @return an {@link AutoCloseable} {@link PackedOutput}.
     */
    public PackedOutput forward(PackedSequence input, Tensor h0, Tensor c0) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        MemorySegment[] handles = Native.lstmForwardPacked(handle, input.handle(), h0, c0);
        PackedSequence outPs = null;
        Tensor hn = null;
        Tensor cn = null;
        try {
            outPs = new PackedSequence(handles[0]);
            hn = new Tensor(handles[1]);
            cn = new Tensor(handles[2]);
            return new PackedOutput(outPs, hn, cn);
        } catch (RuntimeException | Error e) {
            if (outPs != null) outPs.close(); else Native.packedSequenceFree(handles[0]);
            if (hn != null) hn.close(); else smile_tensor_free(handles[1]);
            if (cn != null) cn.close(); else smile_tensor_free(handles[2]);
            throw e;
        }
    }

    /**
     * Compacts parameter tensors into a flat contiguous memory buffer for
     * cuDNN fast-path execution on GPU. Safe to call on CPU as well.
     */
    public void flattenParameters() {
        ensureOpen();
        Native.lstmFlattenParameters(handle);
    }

    /**
     * Loads parameters from a PyTorch-compatible state dictionary and re-flattens
     * parameters for cuDNN fast-path safety.
     *
     * @param stateDict map from parameter name to tensor.
     * @param strict    when {@code true}, requires exact key match.
     */
    public void loadStateDict(Map<String, Tensor> stateDict, boolean strict) {
        ensureOpen();
        Objects.requireNonNull(stateDict, "stateDict");
        Native.loadStateDict(module, stateDict, strict);
        flattenParameters();
    }

    /**
     * Returns an alias to the named learnable parameter tensor, or {@code null} if absent.
     *
     * @param name parameter name (e.g. {@code "weight_ih_l0"}).
     * @return the parameter tensor alias, or {@code null}.
     */
    public Tensor parameter(String name) {
        ensureOpen();
        return Native.moduleParameter(module, name);
    }

    /** Returns {@code weight_ih_l{layer}} for the forward direction.
     *  @param layer zero-based layer index.
     *  @return the weight tensor alias of shape {@code (4 * hiddenSize, inputDim)}. */
    public Tensor weightIh(int layer) { return weightIh(layer, false); }

    /** Returns {@code weight_ih_l{layer}[_reverse]}.
     *  @param layer zero-based layer index.
     *  @param reverse {@code true} for the reverse direction.
     *  @return the weight tensor alias of shape {@code (4 * hiddenSize, inputDim)}. */
    public Tensor weightIh(int layer, boolean reverse) {
        return parameter(paramName("weight_ih", layer, reverse));
    }

    /** Returns {@code weight_hh_l{layer}} for the forward direction.
     *  @param layer zero-based layer index.
     *  @return the weight tensor alias of shape {@code (4 * hiddenSize, outputSize)}. */
    public Tensor weightHh(int layer) { return weightHh(layer, false); }

    /** Returns {@code weight_hh_l{layer}[_reverse]}.
     *  @param layer zero-based layer index.
     *  @param reverse {@code true} for the reverse direction.
     *  @return the weight tensor alias of shape {@code (4 * hiddenSize, outputSize)}. */
    public Tensor weightHh(int layer, boolean reverse) {
        return parameter(paramName("weight_hh", layer, reverse));
    }

    /** Returns {@code bias_ih_l{layer}} for the forward direction, or {@code null} if {@code !hasBias()}.
     *  @param layer zero-based layer index.
     *  @return the bias tensor alias of shape {@code (4 * hiddenSize)}, or {@code null}. */
    public Tensor biasIh(int layer) { return biasIh(layer, false); }

    /** Returns {@code bias_ih_l{layer}[_reverse]}, or {@code null} if {@code !hasBias()}.
     *  @param layer zero-based layer index.
     *  @param reverse {@code true} for the reverse direction.
     *  @return the bias tensor alias of shape {@code (4 * hiddenSize)}, or {@code null}. */
    public Tensor biasIh(int layer, boolean reverse) {
        String key = paramName("bias_ih", layer, reverse);
        return bias ? parameter(key) : null;
    }

    /** Returns {@code bias_hh_l{layer}} for the forward direction, or {@code null} if {@code !hasBias()}.
     *  @param layer zero-based layer index.
     *  @return the bias tensor alias of shape {@code (4 * hiddenSize)}, or {@code null}. */
    public Tensor biasHh(int layer) { return biasHh(layer, false); }

    /** Returns {@code bias_hh_l{layer}[_reverse]}, or {@code null} if {@code !hasBias()}.
     *  @param layer zero-based layer index.
     *  @param reverse {@code true} for the reverse direction.
     *  @return the bias tensor alias of shape {@code (4 * hiddenSize)}, or {@code null}. */
    public Tensor biasHh(int layer, boolean reverse) {
        String key = paramName("bias_hh", layer, reverse);
        return bias ? parameter(key) : null;
    }

    /** Returns {@code weight_hr_l{layer}} for the forward direction, or {@code null} when {@code projSize == 0}.
     *  @param layer zero-based layer index.
     *  @return the projection weight tensor alias of shape {@code (projSize, hiddenSize)}, or {@code null}. */
    public Tensor weightHr(int layer) { return weightHr(layer, false); }

    /** Returns {@code weight_hr_l{layer}[_reverse]}, or {@code null} when {@code projSize == 0}.
     *  @param layer zero-based layer index.
     *  @param reverse {@code true} for the reverse direction.
     *  @return the projection weight tensor alias of shape {@code (projSize, hiddenSize)}, or {@code null}. */
    public Tensor weightHr(int layer, boolean reverse) {
        String key = paramName("weight_hr", layer, reverse);
        return projSize > 0 ? parameter(key) : null;
    }

    private String paramName(String prefix, int layer, boolean reverse) {
        ensureOpen();
        if (layer < 0 || layer >= numLayers) {
            throw new IllegalArgumentException(
                    "layer index must be in [0, " + numLayers + "), got " + layer);
        }
        if (reverse && !bidirectional) {
            throw new IllegalArgumentException(
                    "reverse direction requested on unidirectional LSTMLayer");
        }
        return reverse ? prefix + "_l" + layer + "_reverse" : prefix + "_l" + layer;
    }

    private static void closeAll(AutoCloseable... resources) {
        RuntimeException err = null;
        for (AutoCloseable r : resources) {
            if (r == null) continue;
            try {
                r.close();
            } catch (RuntimeException e) {
                if (err != null) {
                    err.addSuppressed(e);
                } else {
                    err = e;
                }
            } catch (Exception e) {
                RuntimeException wrapped = new RuntimeException(e);
                if (err != null) {
                    err.addSuppressed(wrapped);
                } else {
                    err = wrapped;
                }
            }
        }
        if (err != null) {
            throw err;
        }
    }
}
