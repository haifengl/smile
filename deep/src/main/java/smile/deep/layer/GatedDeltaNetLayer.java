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

import java.lang.foreign.Arena;
import java.util.Objects;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;
import smile.util.AutoScope;

import static smile.torch.smile_torch_h.smile_module_register_parameter;

/**
 * Gated DeltaNet linear-time sequence layer (Yang et al., 2024; Qwen3.5/Qwen4),
 * maintaining an associative {@code (headDim x valueHeadDim)} matrix state per head
 * updated via a gated delta rule (exponential forgetting plus rank-1 error-correcting write):
 * <pre>{@code
 * g_t    = -exp(A_log) * softplus(a_t + dt_bias) <= 0
 * beta_t = sigmoid(b_t) in (0, 1)
 * S_t    = exp(g_t) * S_(t-1) + beta_t * k_t * (v_t - exp(g_t) * S_(t-1)^T k_t)^T
 * o_t    = S_t^T q_t
 * }</pre>
 *
 * <p>Uses a dual-path execution architecture:
 * <ul>
 *   <li><b>Path A (Training / Autograd / General):</b> Autograd-safe chunkwise parallel
 *       WY-representation algorithm via {@link Tensor#solveTriangular} ({@code L > 1})
 *       and direct {@code O(1)} single-step recurrence ({@code L == 1}) in float32
 *       (or float64 for {@link ScalarType#Double} inputs).</li>
 *   <li><b>Path B (CUDA Eval Fast Path):</b> When in {@link #eval()} mode with no
 *       gradient tracking on CUDA and compatible head dimensions, clones the state
 *       (preserving functional immutability) and dispatches to the fused native
 *       {@code smile_recurrent_gated_delta_rule} / {@code smile_causal_conv1d_update}
 *       / {@code smile_rms_norm_gated} kernels.</li>
 * </ul>
 *
 * <p>Default tensor layout is batch-first {@code (N, L, modelDim)} (matching modern
 * SSM/linear-attention conventions); set {@link Options#batchFirst(boolean)} to
 * {@code false} for {@code (L, N, modelDim)}.
 *
 * @author Haifeng Li
 */
public class GatedDeltaNetLayer extends LayerBlock {

    /**
     * Recurrent and short-convolution state carried across steps or chunks.
     *
     * @param convState      causal convolution window {@code [N, convDim, convKernel - 1]},
     *                       or {@code null} when {@code useShortConv == false}.
     * @param recurrentState associative matrix state {@code [N, numHeads, headDim, valueHeadDim]}
     *                       in float32 (or float64 for {@link ScalarType#Double} layers).
     */
    public record State(Tensor convState, Tensor recurrentState) implements AutoCloseable {
        /**
         * Promotes non-null state tensors from the current {@link AutoScope}
         * to its parent scope.
         *
         * @return this state record.
         */
        public State promoteToParent() {
            if (convState != null) convState.promoteToParent();
            if (recurrentState != null) recurrentState.promoteToParent();
            return this;
        }

        @Override
        public void close() {
            RuntimeException err = null;
            if (convState != null) {
                try {
                    convState.close();
                } catch (RuntimeException e) {
                    err = e;
                }
            }
            if (recurrentState != null) {
                try {
                    recurrentState.close();
                } catch (RuntimeException e) {
                    if (err != null) err.addSuppressed(e);
                    else err = e;
                }
            }
            if (err != null) {
                throw err;
            }
        }
    }

    /**
     * Output of a Gated DeltaNet forward pass containing both the projected output
     * sequence and the updated {@link State}.
     *
     * @param output sequence output tensor matching input shape {@code (N, L, modelDim)},
     *               {@code (L, N, modelDim)}, or unbatched {@code (L, modelDim)}.
     * @param state  updated {@link State} after processing the sequence.
     */
    public record Output(Tensor output, State state) implements AutoCloseable {
        /**
         * Promotes output and state tensors from the current {@link AutoScope}
         * to its parent scope.
         *
         * @return this output record.
         */
        public Output promoteToParent() {
            if (output != null) output.promoteToParent();
            if (state != null) state.promoteToParent();
            return this;
        }

        @Override
        public void close() {
            RuntimeException err = null;
            if (output != null) {
                try {
                    output.close();
                } catch (RuntimeException e) {
                    err = e;
                }
            }
            if (state != null) {
                try {
                    state.close();
                } catch (RuntimeException e) {
                    if (err != null) err.addSuppressed(e);
                    else err = e;
                }
            }
            if (err != null) {
                throw err;
            }
        }
    }

    /**
     * Fluent configuration builder for {@link GatedDeltaNetLayer}.
     */
    public static final class Options {
        private final int modelDim;
        private final int numHeads;
        private final int headDim;
        private int numKeyHeads;
        private int valueHeadDim;
        private boolean useShortConv = true;
        private int convKernel = 4;
        private boolean qkL2Norm = true;
        private int chunkSize = 64;
        private double rmsNormEps = 1e-6;
        private boolean batchFirst = true;
        private Device device;
        private ScalarType dtype;

        /**
         * Constructor.
         *
         * @param modelDim input and output model dimension {@code D}.
         * @param numHeads number of value / recurrence heads {@code H_v}.
         * @param headDim  key / query head dimension {@code D_k}.
         */
        public Options(int modelDim, int numHeads, int headDim) {
            this.modelDim = modelDim;
            this.numHeads = numHeads;
            this.headDim = headDim;
            this.numKeyHeads = numHeads;
            this.valueHeadDim = headDim;
        }

        /**
         * Sets the number of key/query heads {@code H_k} (default: {@code numHeads}).
         * Must divide {@code numHeads} evenly.
         *
         * @param numKeyHeads number of key/query heads.
         * @return this options object.
         */
        public Options numKeyHeads(int numKeyHeads) {
            this.numKeyHeads = numKeyHeads;
            return this;
        }

        /**
         * Sets the per-head value dimension {@code D_v} (default: {@code headDim}).
         *
         * @param valueHeadDim per-head value dimension.
         * @return this options object.
         */
        public Options valueHeadDim(int valueHeadDim) {
            this.valueHeadDim = valueHeadDim;
            return this;
        }

        /**
         * Sets whether to apply a causal depthwise short 1D convolution + SiLU
         * to the projected QKV stream (default: {@code true}).
         *
         * @param useShortConv {@code true} to enable the short causal Conv1d.
         * @return this options object.
         */
        public Options useShortConv(boolean useShortConv) {
            this.useShortConv = useShortConv;
            return this;
        }

        /**
         * Sets the causal short convolution kernel size (default: 4).
         *
         * @param convKernel kernel width ({@code >= 1}).
         * @return this options object.
         */
        public Options convKernel(int convKernel) {
            this.convKernel = convKernel;
            return this;
        }

        /**
         * Sets whether to apply L2 normalization to queries and keys along the
         * head dimension (default: {@code true}).
         *
         * @param qkL2Norm {@code true} to L2-normalize Q and K.
         * @return this options object.
         */
        public Options qkL2Norm(boolean qkL2Norm) {
            this.qkL2Norm = qkL2Norm;
            return this;
        }

        /**
         * Sets the chunk size {@code C} for the chunkwise parallel WY algorithm
         * (default: 64).
         *
         * @param chunkSize chunk length ({@code >= 1}).
         * @return this options object.
         */
        public Options chunkSize(int chunkSize) {
            this.chunkSize = chunkSize;
            return this;
        }

        /**
         * Sets the epsilon added for numerical stability in per-head gated RMSNorm
         * (default: {@code 1e-6}).
         *
         * @param eps non-negative finite epsilon.
         * @return this options object.
         */
        public Options rmsNormEps(double eps) {
            this.rmsNormEps = eps;
            return this;
        }

        /**
         * Sets whether 3D inputs/outputs use {@code (N, L, D)} layout instead of
         * {@code (L, N, D)} (default: {@code true}).
         *
         * @param batchFirst {@code true} for batch-first layout.
         * @return this options object.
         */
        public Options batchFirst(boolean batchFirst) {
            this.batchFirst = batchFirst;
            return this;
        }

        /**
         * Sets the initial compute device for parameters.
         *
         * @param device target device, or {@code null} for CPU.
         * @return this options object.
         */
        public Options device(Device device) {
            this.device = device;
            return this;
        }

        /**
         * Sets the initial floating-point dtype for parameters.
         *
         * @param dtype target scalar type, or {@code null} for float32.
         * @return this options object.
         */
        public Options dtype(ScalarType dtype) {
            this.dtype = dtype;
            return this;
        }

        /**
         * Returns the model dimension.
         * @return the model dimension.
         */
        public int modelDim() { return modelDim; }

        /**
         * Returns the number of value/recurrence heads.
         * @return the number of heads.
         */
        public int numHeads() { return numHeads; }

        /**
         * Returns the key/query head dimension.
         * @return the key/query head dimension.
         */
        public int headDim() { return headDim; }

        /**
         * Returns the number of key/query heads.
         * @return the number of key/query heads.
         */
        public int numKeyHeads() { return numKeyHeads; }

        /**
         * Returns the value head dimension.
         * @return the value head dimension.
         */
        public int valueHeadDim() { return valueHeadDim; }

        /**
         * Returns whether short causal convolution is enabled.
         * @return {@code true} if enabled.
         */
        public boolean useShortConv() { return useShortConv; }

        /**
         * Returns the short convolution kernel width.
         * @return the kernel width.
         */
        public int convKernel() { return convKernel; }

        /**
         * Returns whether Q/K L2 normalization is enabled.
         * @return {@code true} if enabled.
         */
        public boolean qkL2Norm() { return qkL2Norm; }

        /**
         * Returns the WY chunk size.
         * @return the chunk size.
         */
        public int chunkSize() { return chunkSize; }

        /**
         * Returns the gated RMSNorm epsilon.
         * @return the epsilon.
         */
        public double rmsNormEps() { return rmsNormEps; }

        /**
         * Returns whether batch-first layout is enabled.
         * @return {@code true} if batch-first.
         */
        public boolean batchFirst() { return batchFirst; }

        /**
         * Returns the configured device, or {@code null}.
         * @return the device or {@code null}.
         */
        public Device device() { return device; }

        /**
         * Returns the configured dtype, or {@code null}.
         * @return the dtype or {@code null}.
         */
        public ScalarType dtype() { return dtype; }

        void validate() {
            if (modelDim <= 0) {
                throw new IllegalArgumentException("modelDim must be positive: " + modelDim);
            }
            if (numHeads <= 0) {
                throw new IllegalArgumentException("numHeads must be positive: " + numHeads);
            }
            if (headDim <= 0) {
                throw new IllegalArgumentException("headDim must be positive: " + headDim);
            }
            if (numKeyHeads <= 0 || (numHeads % numKeyHeads) != 0) {
                throw new IllegalArgumentException(
                        "numKeyHeads (" + numKeyHeads + ") must be positive and divide numHeads (" + numHeads + ")");
            }
            if (valueHeadDim <= 0) {
                throw new IllegalArgumentException("valueHeadDim must be positive: " + valueHeadDim);
            }
            if (convKernel <= 0) {
                throw new IllegalArgumentException("convKernel must be positive: " + convKernel);
            }
            if (chunkSize <= 0) {
                throw new IllegalArgumentException("chunkSize must be positive: " + chunkSize);
            }
            if (!Double.isFinite(rmsNormEps) || rmsNormEps < 0.0) {
                throw new IllegalArgumentException("rmsNormEps must be finite and non-negative: " + rmsNormEps);
            }
        }
    }

    private final int modelDim;
    private final int numHeads;
    private final int numKeyHeads;
    private final int headDim;
    private final int valueHeadDim;
    private final int keyDim;
    private final int valDim;
    private final int convDim;
    private final boolean useShortConv;
    private final int convKernel;
    private final boolean qkL2Norm;
    private final int chunkSize;
    private final double rmsNormEps;
    private final boolean batchFirst;

    private final LinearLayer qkvProj;
    private final Conv1dLayer conv1d;
    private final LinearLayer aProj;
    private final LinearLayer bProj;
    private final LinearLayer zProj;
    private final LinearLayer outProj;

    /**
     * Creates a new fluent {@link Options} builder for {@link GatedDeltaNetLayer}.
     *
     * @param modelDim input and output model dimension.
     * @param numHeads number of value / recurrence heads.
     * @param headDim  key / query head dimension.
     * @return a new {@link Options} instance.
     */
    public static Options options(int modelDim, int numHeads, int headDim) {
        return new Options(modelDim, numHeads, headDim);
    }

    /**
     * Creates a Gated DeltaNet layer with default options ({@code useShortConv=true},
     * {@code convKernel=4}, {@code qkL2Norm=true}, {@code chunkSize=64}, {@code batchFirst=true}).
     *
     * @param modelDim input and output model dimension.
     * @param numHeads number of heads.
     * @param headDim  per-head dimension.
     */
    public GatedDeltaNetLayer(int modelDim, int numHeads, int headDim) {
        this(options(modelDim, numHeads, headDim));
    }

    /**
     * Creates a Gated DeltaNet layer from the given {@link Options}.
     *
     * @param options layer configuration options.
     */
    public GatedDeltaNetLayer(Options options) {
        super("GatedDeltaNet");
        Objects.requireNonNull(options, "options");
        options.validate();

        this.modelDim = options.modelDim();
        this.numHeads = options.numHeads();
        this.numKeyHeads = options.numKeyHeads();
        this.headDim = options.headDim();
        this.valueHeadDim = options.valueHeadDim();
        this.keyDim = numKeyHeads * headDim;
        this.valDim = numHeads * valueHeadDim;
        this.convDim = 2 * keyDim + valDim;
        this.useShortConv = options.useShortConv();
        this.convKernel = options.convKernel();
        this.qkL2Norm = options.qkL2Norm();
        this.chunkSize = options.chunkSize();
        this.rmsNormEps = options.rmsNormEps();
        this.batchFirst = options.batchFirst();

        this.qkvProj = new LinearLayer(modelDim, convDim, false);
        add("qkv_proj", qkvProj);
        if (useShortConv) {
            this.conv1d = Conv1dLayer.causal(convDim, convDim, convKernel, 1, convDim, false);
            add("conv1d", conv1d);
        } else {
            this.conv1d = null;
        }
        this.aProj = new LinearLayer(modelDim, numHeads, false);
        this.bProj = new LinearLayer(modelDim, numHeads, false);
        this.zProj = new LinearLayer(modelDim, valDim, false);
        this.outProj = new LinearLayer(valDim, modelDim, false);
        add("a_proj", aProj);
        add("b_proj", bProj);
        add("z_proj", zProj);
        add("out_proj", outProj);

        // Register standalone learnable parameters: a_log ~ log(U(1, 16)), dt_bias = 1, norm_weight = 1
        registerParameter("a_log", initALog(numHeads));
        registerParameter("dt_bias", Tensor.ones(numHeads));
        registerParameter("norm_weight", Tensor.ones(valueHeadDim));

        if (options.dtype() != null) {
            Device dev = options.device() != null ? options.device() : Device.CPU();
            to(dev, options.dtype());
        } else if (options.device() != null) {
            to(options.device());
        }
    }

    private static Tensor initALog(int numHeads) {
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor res = Tensor.rand(numHeads).mul(15.0).add(1.0).log();
            res.promoteToParent();
            return res;
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public GatedDeltaNetLayer to(Device device) {
        Objects.requireNonNull(device, "device");
        super.to(device);
        return this;
    }

    @Override
    public GatedDeltaNetLayer to(Device device, ScalarType dtype) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(dtype, "dtype");
        super.to(device, dtype);
        return this;
    }

    private void registerParameter(String name, Tensor tensor) {
        try (Tensor p = tensor) {
            p.setRequireGrad(true);
            try (Arena arena = Arena.ofConfined()) {
                smile_module_register_parameter(module, arena.allocateFrom(name), p.handle());
            }
        }
    }

    /**
     * Returns an alias to the named learnable parameter tensor registered on this layer,
     * or {@code null} if absent.
     *
     * @param name the parameter name (e.g. {@code "a_log"}, {@code "dt_bias"},
     *             {@code "norm_weight"}, {@code "qkv_proj.weight"}).
     * @return the parameter tensor alias, or {@code null}.
     */
    public Tensor parameter(String name) {
        return Native.moduleParameter(module, name);
    }

    /**
     * Allocates a zero-initialized {@link State} for {@code batchSize} on this layer's
     * current device and dtype.
     *
     * @param batchSize positive batch size {@code N}.
     * @return a zero-initialized {@link State}.
     */
    public State initState(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive: " + batchSize);
        }
        Device dev;
        ScalarType dt;
        try (Tensor w = qkvProj.weight()) {
            dev = w.device();
            dt = w.dtype();
        }
        ScalarType stateDtype = (dt == ScalarType.Double) ? ScalarType.Double : ScalarType.Float;
        Tensor cState = useShortConv
                ? Tensor.zeros(new Tensor.Options().device(dev).dtype(dt), batchSize, convDim, convKernel - 1)
                : null;
        try {
            Tensor rState = Tensor.zeros(
                    new Tensor.Options().device(dev).dtype(stateDtype),
                    batchSize, numHeads, headDim, valueHeadDim);
            return new State(cState, rState);
        } catch (RuntimeException | Error e) {
            if (cState != null) cState.close();
            throw e;
        }
    }

    /**
     * Stateless sequence forward pass with zero initial state, returning only the
     * sequence output tensor. Works directly inside {@link SequentialBlock}.
     *
     * @param input 2D {@code (L, modelDim)} or 3D {@code (N, L, modelDim)} / {@code (L, N, modelDim)} input.
     * @return the output sequence tensor matching {@code input}'s shape.
     */
    @Override
    public Tensor forward(Tensor input) {
        return forwardInternal(input, null, false).output();
    }

    /**
     * Forward pass with zero initial state, returning both the sequence output
     * and the final {@link State}.
     *
     * @param input 2D or 3D input sequence tensor.
     * @return an {@link AutoCloseable} {@link Output} containing {@code (output, state)}.
     */
    public Output forwardWithState(Tensor input) {
        return forward(input, null);
    }

    /**
     * Forward pass starting from an optional prior {@link State} (never mutates
     * {@code initialState}).
     *
     * @param input        2D {@code (L, modelDim)} or 3D input sequence tensor.
     * @param initialState optional prior {@link State} (may be {@code null}; individual
     *                     fields inside {@code initialState} may also be {@code null}).
     * @return an {@link AutoCloseable} {@link Output} containing {@code (output, state)}.
     */
    public Output forward(Tensor input, State initialState) {
        return forwardInternal(input, initialState, true);
    }

    private Output forwardInternal(Tensor input, State initialState, boolean needState) {
        Objects.requireNonNull(input, "input");
        int ndim = input.dim();
        if (ndim != 2 && ndim != 3) {
            throw new IllegalArgumentException(
                    "GatedDeltaNetLayer input must be 2D or 3D, got " + ndim + "D");
        }
        boolean isBatched = (ndim == 3);
        long featDim = input.size(ndim - 1);
        if (featDim != modelDim) {
            throw new IllegalArgumentException(
                    "GatedDeltaNetLayer expected input feature size " + modelDim + ", got " + featDim);
        }

        Tensor prevConv = initialState != null ? initialState.convState() : null;
        Tensor prevRec = initialState != null ? initialState.recurrentState() : null;
        if (!useShortConv && prevConv != null) {
            throw new IllegalArgumentException(
                    "convState must be null when useShortConv is false");
        }

        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor x;
            if (!isBatched) {
                x = input.unsqueeze(0); // [1, L, D]
            } else if (batchFirst) {
                x = input;
            } else {
                x = input.transpose(0, 1); // [L, N, D] -> [N, L, D]
            }

            long batch = x.size(0);
            long seqLen = x.size(1);
            if (seqLen <= 0) {
                throw new IllegalArgumentException(
                        "GatedDeltaNetLayer sequence length must be positive, got " + seqLen);
            }
            Device dev = x.device();
            ScalarType origDtype = x.dtype();

            validateStateShapes(prevConv, prevRec, batch);

            boolean canUseCudaEvalFastPath = !isTraining()
                    && !input.getRequireGrad()
                    && (prevConv == null || !prevConv.getRequireGrad())
                    && (prevRec == null || !prevRec.getRequireGrad())
                    && dev.isCUDA()
                    && origDtype != ScalarType.Double
                    && headDim <= 256
                    && valueHeadDim <= 256;

            Tensor[] result = null;
            if (canUseCudaEvalFastPath) {
                result = tryCudaEvalFastPath(x, prevConv, prevRec, batch, seqLen, dev, origDtype, needState);
            }
            if (result == null) {
                result = forwardAutogradPath(x, prevConv, prevRec, batch, seqLen, dev, origDtype, needState);
            }

            Tensor y = result[0]; // [N, L, D]
            Tensor nextConv = result[1];
            Tensor nextRec = result[2];

            Tensor finalOut;
            if (!isBatched) {
                finalOut = y.squeeze(0);
            } else if (batchFirst) {
                finalOut = y;
            } else {
                finalOut = y.transpose(0, 1).contiguous();
            }

            finalOut.promoteToParent();
            if (!needState) {
                return new Output(finalOut, null);
            }
            if (nextConv != null) {
                nextConv = nextConv.contiguous();
                nextConv.promoteToParent();
            }
            if (nextRec != null) {
                nextRec = nextRec.contiguous();
                nextRec.promoteToParent();
            }
            return new Output(finalOut, new State(nextConv, nextRec));
        } finally {
            Tensor.pop();
        }
    }

    private void validateStateShapes(Tensor prevConv, Tensor prevRec, long batch) {
        if (prevConv != null) {
            if (prevConv.dim() != 3
                    || prevConv.size(0) != batch
                    || prevConv.size(1) != convDim
                    || prevConv.size(2) != convKernel - 1) {
                throw new IllegalArgumentException(
                        "convState must have shape (" + batch + ", " + convDim + ", " + (convKernel - 1) + ")");
            }
        }
        if (prevRec != null) {
            if (prevRec.dim() != 4
                    || prevRec.size(0) != batch
                    || prevRec.size(1) != numHeads
                    || prevRec.size(2) != headDim
                    || prevRec.size(3) != valueHeadDim) {
                throw new IllegalArgumentException(
                        "recurrentState must have shape (" + batch + ", " + numHeads
                                + ", " + headDim + ", " + valueHeadDim + ")");
            }
        }
    }

    /**
     * Path B: CUDA eval fast path delegating to existing fused native kernels
     * without mutating the caller's input state. Returns {@code null} to fall back
     * to Path A if any native symbol is unavailable.
     */
    private Tensor[] tryCudaEvalFastPath(
            Tensor x, Tensor prevConv, Tensor prevRec,
            long batch, long seqLen, Device dev, ScalarType origDtype, boolean needState) {
        try (var noGrad = Tensor.noGradGuard()) {
            Tensor qkvRaw = qkvProj.forward(x); // [B, L, convDim]
            Tensor aRaw = aProj.forward(x);     // [B, L, Hv]
            Tensor bRaw = bProj.forward(x);     // [B, L, Hv]
            Tensor zRaw = zProj.forward(x);     // [B, L, Hv*Dv]

            Tensor qkvStream;
            Tensor nextConv = null;
            if (useShortConv) {
                Tensor qkvT = qkvRaw.transpose(1, 2).contiguous(); // [B, C, L]
                if (convKernel == 1) {
                    qkvStream = conv1d.forward(qkvT).silu().transpose(1, 2);
                    if (needState) {
                        nextConv = Tensor.zeros(new Tensor.Options().device(dev).dtype(origDtype),
                                batch, convDim, 0);
                    }
                } else {
                    Tensor convStateCopy;
                    if (prevConv != null) {
                        convStateCopy = (prevConv.device().equals(dev) && prevConv.dtype() == origDtype)
                                ? prevConv.copy().contiguous()
                                : prevConv.to(dev, origDtype).contiguous();
                    } else {
                        convStateCopy = Tensor.zeros(new Tensor.Options().device(dev).dtype(origDtype),
                                batch, convDim, convKernel - 1);
                    }
                    Tensor convWeight = conv1d.weight();
                    Tensor convOut = Native.causalConv1dUpdate(qkvT, convStateCopy, convWeight);
                    if (convOut == null) {
                        return null; // fall back to Path A
                    }
                    qkvStream = convOut.transpose(1, 2);
                    if (needState) {
                        nextConv = convStateCopy;
                    }
                }
            } else {
                qkvStream = qkvRaw.silu();
            }

            Tensor q = qkvStream.narrow(2, 0, keyDim).reshape(batch, seqLen, numKeyHeads, headDim);
            Tensor k = qkvStream.narrow(2, keyDim, keyDim).reshape(batch, seqLen, numKeyHeads, headDim);
            Tensor v = qkvStream.narrow(2, 2L * keyDim, valDim).reshape(batch, seqLen, numHeads, valueHeadDim);
            if (numHeads != numKeyHeads) {
                int rep = numHeads / numKeyHeads;
                q = repeatHeads(q, rep);
                k = repeatHeads(k, rep);
            }

            Tensor aLog = Native.moduleParameter(module, "a_log").to(ScalarType.Float);
            Tensor dtBias = Native.moduleParameter(module, "dt_bias").to(ScalarType.Float);
            Tensor g = aLog.exp().neg().mul(aRaw.to(ScalarType.Float).add(dtBias).softplus());
            Tensor beta = bRaw.to(ScalarType.Float).sigmoid();

            Tensor recStateCopy;
            if (prevRec != null) {
                recStateCopy = (prevRec.device().equals(dev) && prevRec.dtype() == ScalarType.Float)
                        ? prevRec.copy().contiguous()
                        : prevRec.to(dev, ScalarType.Float).contiguous();
            } else {
                recStateCopy = Tensor.zeros(new Tensor.Options().device(dev).dtype(ScalarType.Float),
                        batch, numHeads, headDim, valueHeadDim);
            }

            Tensor coreOut = Native.recurrentGatedDeltaRule(q, k, v, g, beta, recStateCopy, qkL2Norm);
            if (coreOut == null) {
                return null; // fall back to Path A
            }

            Tensor zReshaped = zRaw.reshape(batch, seqLen, numHeads, valueHeadDim);
            Tensor normWeight = Native.moduleParameter(module, "norm_weight");
            Tensor normed = Native.rmsNormGated(coreOut, zReshaped, normWeight, rmsNormEps);
            if (normed == null) {
                normed = gatedRmsNormAutograd(coreOut, zReshaped, normWeight, ScalarType.Float, origDtype);
            }
            Tensor y = outProj.forward(normed.reshape(batch, seqLen, valDim));
            return new Tensor[]{y, nextConv, needState ? recStateCopy : null};
        }
    }

    /**
     * Path A: Autograd-safe chunkwise parallel WY ({@code L > 1}) and direct {@code O(1)}
     * single-step recurrence ({@code L == 1}).
     */
    private Tensor[] forwardAutogradPath(
            Tensor x, Tensor prevConv, Tensor prevRec,
            long batch, long seqLen, Device dev, ScalarType origDtype, boolean needState) {
        Tensor qkvRaw = qkvProj.forward(x); // [B, L, convDim]
        Tensor aRaw = aProj.forward(x);     // [B, L, Hv]
        Tensor bRaw = bProj.forward(x);     // [B, L, Hv]
        Tensor zRaw = zProj.forward(x);     // [B, L, Hv*Dv]

        Tensor qkvStream;
        Tensor nextConv = null;
        if (useShortConv) {
            Tensor[] convRes = applyShortConv(qkvRaw, prevConv, batch, seqLen, dev, origDtype, needState);
            qkvStream = convRes[0];
            nextConv = convRes[1];
        } else {
            qkvStream = qkvRaw.silu();
        }

        // Split Q, K, V in [B, L, H, D]
        Tensor q = qkvStream.narrow(2, 0, keyDim).reshape(batch, seqLen, numKeyHeads, headDim);
        Tensor k = qkvStream.narrow(2, keyDim, keyDim).reshape(batch, seqLen, numKeyHeads, headDim);
        Tensor v = qkvStream.narrow(2, 2L * keyDim, valDim).reshape(batch, seqLen, numHeads, valueHeadDim);

        if (numHeads != numKeyHeads) {
            int rep = numHeads / numKeyHeads;
            q = repeatHeads(q, rep);
            k = repeatHeads(k, rep);
        }

        ScalarType scanDtype = (origDtype == ScalarType.Double) ? ScalarType.Double : ScalarType.Float;
        Tensor qScan = (q.dtype() == scanDtype) ? q : q.to(scanDtype);
        Tensor kScan = (k.dtype() == scanDtype) ? k : k.to(scanDtype);
        Tensor vScan = (v.dtype() == scanDtype) ? v : v.to(scanDtype);

        if (qkL2Norm) {
            qScan = l2NormLast(qScan);
            kScan = l2NormLast(kScan);
        }
        double scale = 1.0 / Math.sqrt(headDim);
        qScan = qScan.mul(scale);

        Tensor aLog = Native.moduleParameter(module, "a_log");
        Tensor dtBias = Native.moduleParameter(module, "dt_bias");
        Tensor aLogScan = (aLog.dtype() == scanDtype) ? aLog : aLog.to(scanDtype);
        Tensor dtBiasScan = (dtBias.dtype() == scanDtype) ? dtBias : dtBias.to(scanDtype);
        Tensor aScan = (aRaw.dtype() == scanDtype) ? aRaw : aRaw.to(scanDtype);
        Tensor bScan = (bRaw.dtype() == scanDtype) ? bRaw : bRaw.to(scanDtype);

        // g = -exp(a_log) * softplus(a + dt_bias) <= 0, beta = sigmoid(b)
        Tensor gScan = aLogScan.exp().neg().mul(aScan.add(dtBiasScan).softplus()); // [B, L, Hv]
        Tensor betaScan = bScan.sigmoid();                                         // [B, L, Hv]

        // Transpose to [B, Hv, L, *]
        Tensor qBH = qScan.transpose(1, 2);
        Tensor kBH = kScan.transpose(1, 2);
        Tensor vBH = vScan.transpose(1, 2);
        Tensor gBH = gScan.transpose(1, 2);
        Tensor betaBH = betaScan.transpose(1, 2);

        Tensor sPrev = prevRec != null
                ? (prevRec.dtype() == scanDtype ? prevRec : prevRec.to(scanDtype))
                : Tensor.zeros(new Tensor.Options().device(dev).dtype(scanDtype),
                        batch, numHeads, headDim, valueHeadDim);

        Tensor[] core;
        if (seqLen == 1) {
            core = stepDeltaRecurrence(qBH, kBH, vBH, gBH, betaBH, sPrev);
        } else {
            core = chunkwiseWYRecurrence(qBH, kBH, vBH, gBH, betaBH, sPrev, batch, seqLen, dev, scanDtype);
        }

        Tensor oBH = core[0];     // [B, Hv, L, Dv]
        Tensor sFinal = core[1];  // [B, Hv, Dk, Dv]

        Tensor oBLHV = oBH.transpose(1, 2); // [B, L, Hv, Dv]
        Tensor zReshaped = zRaw.reshape(batch, seqLen, numHeads, valueHeadDim);
        Tensor normWeight = Native.moduleParameter(module, "norm_weight");
        Tensor normed = gatedRmsNormAutograd(oBLHV, zReshaped, normWeight, scanDtype, origDtype);
        Tensor y = outProj.forward(normed.reshape(batch, seqLen, valDim));
        return new Tensor[]{y, nextConv, needState ? sFinal : null};
    }

    private Tensor[] applyShortConv(
            Tensor qkvRaw, Tensor prevConv,
            long batch, long seqLen, Device dev, ScalarType origDtype, boolean needState) {
        Tensor qkvT = qkvRaw.transpose(1, 2); // [B, C, L]
        int stateLen = convKernel - 1;
        Tensor convOut;
        Tensor nextConv = null;

        if (stateLen == 0) {
            convOut = conv1d.forward(qkvT).silu();
            if (needState) {
                nextConv = Tensor.zeros(new Tensor.Options().device(dev).dtype(origDtype),
                        batch, convDim, 0);
            }
        } else if (prevConv == null) {
            convOut = conv1d.forward(qkvT).silu();
            if (needState) {
                if (seqLen >= stateLen) {
                    nextConv = qkvT.narrow(2, seqLen - stateLen, stateLen).contiguous();
                } else {
                    nextConv = qkvT.pad(new long[]{stateLen - seqLen, 0}, 0.0);
                }
            }
        } else {
            Tensor cPrev = (prevConv.dtype() == origDtype) ? prevConv : prevConv.to(origDtype);
            Tensor window = Tensor.cat(2, cPrev, qkvT); // [B, C, stateLen + L]
            convOut = conv1d.forwardUnpadded(window).silu();
            if (needState) {
                nextConv = window.narrow(2, seqLen, stateLen).contiguous();
            }
        }
        return new Tensor[]{convOut.transpose(1, 2), nextConv};
    }

    /** Direct autograd-safe O(1) delta-rule step for L == 1. */
    private Tensor[] stepDeltaRecurrence(
            Tensor qBH, Tensor kBH, Tensor vBH, Tensor gBH, Tensor betaBH, Tensor sPrev) {
        // qBH/kBH: [B, H, 1, Dk], vBH: [B, H, 1, Dv], gBH/betaBH: [B, H, 1], sPrev: [B, H, Dk, Dv]
        Tensor alpha = gBH.exp().unsqueeze(-1);                    // [B, H, 1, 1]
        Tensor sDecayed = sPrev.mul(alpha);                        // [B, H, Dk, Dv]
        Tensor kv = kBH.matmul(sDecayed);                          // [B, H, 1, Dv]
        Tensor delta = vBH.sub(kv).mul(betaBH.unsqueeze(-1));      // [B, H, 1, Dv]
        Tensor sNext = sDecayed.add(kBH.transpose(-2, -1).matmul(delta)); // [B, H, Dk, Dv]
        Tensor o = qBH.matmul(sNext);                              // [B, H, 1, Dv]
        return new Tensor[]{o, sNext};
    }

    /**
     * Autograd-safe chunkwise parallel WY algorithm for {@code L > 1}.
     * Zero-pads tail after gate computation so padded steps have {@code g = 0, beta = 0}
     * (leaving the final state {@code S_final} mathematically identical to step {@code L - 1}).
     */
    private Tensor[] chunkwiseWYRecurrence(
            Tensor qBH, Tensor kBH, Tensor vBH, Tensor gBH, Tensor betaBH, Tensor sInit,
            long batch, long seqLen, Device dev, ScalarType scanDtype) {
        int c = (int) Math.min(chunkSize, seqLen);
        long numChunks = (seqLen + c - 1) / c;
        long paddedLen = numChunks * c;
        long padAmt = paddedLen - seqLen;

        Tensor qPad = padAmt > 0 ? qBH.pad(new long[]{0, 0, 0, padAmt}, 0.0) : qBH;
        Tensor kPad = padAmt > 0 ? kBH.pad(new long[]{0, 0, 0, padAmt}, 0.0) : kBH;
        Tensor vPad = padAmt > 0 ? vBH.pad(new long[]{0, 0, 0, padAmt}, 0.0) : vBH;
        Tensor gPad = padAmt > 0 ? gBH.pad(new long[]{0, padAmt}, 0.0) : gBH;
        Tensor betaPad = padAmt > 0 ? betaBH.pad(new long[]{0, padAmt}, 0.0) : betaBH;

        // Reshape into [B, H, Nc, C, *]
        Tensor qC = qPad.reshape(batch, numHeads, numChunks, c, headDim);
        Tensor kC = kPad.reshape(batch, numHeads, numChunks, c, headDim);
        Tensor vC = vPad.reshape(batch, numHeads, numChunks, c, valueHeadDim);
        Tensor gC = gPad.reshape(batch, numHeads, numChunks, c);
        Tensor betaC = betaPad.reshape(batch, numHeads, numChunks, c);

        // 1. Cumulative log-decay within each chunk: G_{c, i} = sum_{j<=i} g_{c, j} <= 0
        Tensor gCum = gC.cumsum(-1); // [B, H, Nc, C]

        // 2. Pairwise decay matrices (mask BEFORE exp to prevent exp(+huge) * 0 = NaN!)
        Tensor gDiff = gCum.unsqueeze(-1).sub(gCum.unsqueeze(-2)); // [B, H, Nc, C, C]
        Tensor gamma = gDiff.tril(0).exp().tril(0);                // [B, H, Nc, C, C] (i >= j)
        Tensor decayStrict = gDiff.tril(-1).exp().tril(-1);        // [B, H, Nc, C, C] (i > j)

        // Strictly lower-triangular M = beta_i * exp(G_i - G_j) * <k_i, k_j> for i > j
        Tensor kk = kC.matmul(kC.transpose(-2, -1));               // [B, H, Nc, C, C]
        Tensor mStrict = kk.mul(decayStrict).mul(betaC.unsqueeze(-1));
        Tensor eye = eyeMatrix(c, dev, scanDtype).reshape(1, 1, 1, c, c);
        Tensor aTri = eye.add(mStrict);                            // unit lower-triangular I + M

        // 3. Solve (I + M) [U, W] = [beta * V, (beta * exp(G)) * K] in parallel across all chunks
        Tensor gCumExp = gCum.exp();                               // [B, H, Nc, C]
        Tensor rhsU = vC.mul(betaC.unsqueeze(-1));                 // [B, H, Nc, C, Dv]
        Tensor rhsW = kC.mul(betaC.mul(gCumExp).unsqueeze(-1));    // [B, H, Nc, C, Dk]
        Tensor rhs = Tensor.cat(-1, rhsU, rhsW);                   // [B, H, Nc, C, Dv + Dk]
        Tensor uw = Tensor.solveTriangular(aTri, rhs, false, true, true);
        Tensor uAll = uw.narrow(-1, 0, valueHeadDim);              // [B, H, Nc, C, Dv]
        Tensor wAll = uw.narrow(-1, valueHeadDim, headDim);        // [B, H, Nc, C, Dk]

        // Precompute intra-chunk attention weights (Q K^T) * Gamma and scaled Q, K factors
        Tensor qkGamma = qC.matmul(kC.transpose(-2, -1)).mul(gamma);       // [B, H, Nc, C, C]
        Tensor qDecayed = qC.mul(gCumExp.unsqueeze(-1));                    // [B, H, Nc, C, Dk]
        Tensor gEnd = gCum.narrow(-1, c - 1, 1);                            // [B, H, Nc, 1]
        Tensor gEndExp = gEnd.exp().unsqueeze(-1);                          // [B, H, Nc, 1, 1]
        Tensor kToEnd = kC.mul(gEnd.sub(gCum).exp().unsqueeze(-1));         // [B, H, Nc, C, Dk]

        // 4. Inter-chunk loop over Nc = ceil(L / C) chunks
        Tensor state = sInit; // [B, H, Dk, Dv]
        Tensor[] chunkOutputs = new Tensor[(int) numChunks];
        for (int idx = 0; idx < numChunks; idx++) {
            Tensor uChunk = uAll.narrow(2, idx, 1).squeeze(2);              // [B, H, C, Dv]
            Tensor wChunk = wAll.narrow(2, idx, 1).squeeze(2);              // [B, H, C, Dk]
            Tensor qDecChunk = qDecayed.narrow(2, idx, 1).squeeze(2);       // [B, H, C, Dk]
            Tensor qkGChunk = qkGamma.narrow(2, idx, 1).squeeze(2);         // [B, H, C, C]
            Tensor gEndChunk = gEndExp.narrow(2, idx, 1).squeeze(2);        // [B, H, 1, 1]
            Tensor kEndChunk = kToEnd.narrow(2, idx, 1).squeeze(2);         // [B, H, C, Dk]

            Tensor uTilde = uChunk.sub(wChunk.matmul(state));               // [B, H, C, Dv]
            Tensor oChunk = qDecChunk.matmul(state).add(qkGChunk.matmul(uTilde)); // [B, H, C, Dv]
            state = state.mul(gEndChunk).add(kEndChunk.transpose(-2, -1).matmul(uTilde));
            chunkOutputs[idx] = oChunk;
        }

        Tensor oPad = (numChunks == 1)
                ? chunkOutputs[0]
                : Tensor.cat(2, chunkOutputs); // [B, H, paddedLen, Dv]
        Tensor oOut = padAmt > 0 ? oPad.narrow(2, 0, seqLen) : oPad;
        return new Tensor[]{oOut, state};
    }

    private static Tensor eyeMatrix(int size, Device dev, ScalarType dtype) {
        if (dtype == ScalarType.Double) {
            double[] data = new double[size * size];
            for (int i = 0; i < size; i++) {
                data[i * size + i] = 1.0;
            }
            Tensor eye = Tensor.of(data, size, size);
            return eye.device().equals(dev) ? eye : eye.to(dev);
        }
        float[] data = new float[size * size];
        for (int i = 0; i < size; i++) {
            data[i * size + i] = 1.0f;
        }
        Tensor eye = Tensor.of(data, size, size);
        return (eye.device().equals(dev) && eye.dtype() == dtype) ? eye : eye.to(dev, dtype);
    }

    private static Tensor l2NormLast(Tensor x) {
        Tensor invNorm = x.mul(x).sum(-1, true).add(1e-6).rsqrt();
        return x.mul(invNorm);
    }

    private static Tensor repeatHeads(Tensor x, int rep) {
        long[] s = x.shape(); // [B, L, Hk, D]
        return x.unsqueeze(3)
                .expand(s[0], s[1], s[2], rep, s[3])
                .reshape(s[0], s[1], s[2] * rep, s[3]);
    }

    private Tensor gatedRmsNormAutograd(
            Tensor o, Tensor z, Tensor normWeight, ScalarType scanDtype, ScalarType origDtype) {
        Tensor oScan = (o.dtype() == scanDtype) ? o : o.to(scanDtype);
        Tensor zScan = (z.dtype() == scanDtype) ? z : z.to(scanDtype);
        Tensor wScan = (normWeight.dtype() == scanDtype) ? normWeight : normWeight.to(scanDtype);
        Tensor invRms = oScan.mul(oScan).mean(-1, true).add(rmsNormEps).rsqrt();
        Tensor gated = oScan.mul(invRms).mul(wScan).mul(zScan.silu());
        return (origDtype == scanDtype) ? gated : gated.to(origDtype);
    }

    /**
     * Returns the model dimension {@code D}.
     * @return the model dimension.
     */
    public int modelDim() { return modelDim; }

    /**
     * Returns the number of value/recurrence heads {@code H_v}.
     * @return the number of heads.
     */
    public int numHeads() { return numHeads; }

    /**
     * Returns the number of key/query heads {@code H_k}.
     * @return the number of key/query heads.
     */
    public int numKeyHeads() { return numKeyHeads; }

    /**
     * Returns the key/query head dimension {@code D_k}.
     * @return the key/query head dimension.
     */
    public int headDim() { return headDim; }

    /**
     * Returns the value head dimension {@code D_v}.
     * @return the value head dimension.
     */
    public int valueHeadDim() { return valueHeadDim; }

    /**
     * Returns {@code true} if short causal convolution is enabled.
     * @return {@code true} if enabled.
     */
    public boolean useShortConv() { return useShortConv; }

    /**
     * Returns the short causal convolution kernel size.
     * @return the kernel size.
     */
    public int convKernel() { return convKernel; }

    /**
     * Returns {@code true} if Q/K L2 normalization is enabled.
     * @return {@code true} if enabled.
     */
    public boolean qkL2Norm() { return qkL2Norm; }

    /**
     * Returns the WY chunk size.
     * @return the chunk size.
     */
    public int chunkSize() { return chunkSize; }

    /**
     * Returns the gated RMSNorm epsilon.
     * @return the epsilon.
     */
    public double rmsNormEps() { return rmsNormEps; }

    /**
     * Returns {@code true} if 3D inputs/outputs use batch-first layout.
     * @return {@code true} if batch-first.
     */
    public boolean isBatchFirst() { return batchFirst; }
}
