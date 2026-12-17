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
 * Mamba-2 Structured State Space Duality (SSD) layer (Dao &amp; Gu, 2024).
 *
 * <p>Uses per-head scalar-times-identity state decay ({@code A_t = a_t * I}), allowing
 * multi-step sequence training ({@code L > 1}) to run as a 4-step chunked SSD algorithm
 * composed purely of batched matrix multiplications with full LibTorch autograd, while
 * single-step inference ({@code L == 1}) automatically dispatches to an algebraically
 * identical {@code O(1)} recurrent step:
 * <pre>{@code
 * Delta_t = softplus(dt_raw_t + dt_bias) > 0
 * a_t     = -exp(A_log) * Delta_t <= 0
 * S_t     = exp(a_t) * S_(t-1) + (Delta_t * X_t) (x) B_t
 * y_t     = S_t C_t + D_skip * X_t
 * }</pre>
 *
 * <p>Default tensor layout is batch-first {@code (N, L, modelDim)}; set
 * {@link Options#batchFirst(boolean)} to {@code false} for {@code (L, N, modelDim)}.
 *
 * @author Haifeng Li
 */
public class Mamba2Layer extends LayerBlock {

    /**
     * Threshold above which Step 3 (inter-chunk state scan) switches from the
     * {@code O(Nc^2)} parallel chunk matmul to an {@code O(Nc)} sequential chunk
     * loop to bound memory to {@code O(L)} on ultra-long sequences.
     */
    private static final int PARALLEL_INTER_CHUNK_LIMIT = 1024;

    /**
     * Convolution and SSM recurrent state carried across streaming steps or chunks.
     *
     * @param convState causal convolution window {@code [N, dInner + 2 * numGroups * stateSize, convKernel - 1]}.
     * @param ssmState  SSM state tensor {@code [N, numHeads, headDim, stateSize]} in float32
     *                  (or float64 for {@link ScalarType#Double} layers).
     */
    public record State(Tensor convState, Tensor ssmState) implements AutoCloseable {
        /**
         * Promotes non-null state tensors from the current {@link AutoScope}
         * to its parent scope.
         *
         * @return this state record.
         */
        public State promoteToParent() {
            if (convState != null) convState.promoteToParent();
            if (ssmState != null) ssmState.promoteToParent();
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
            if (ssmState != null) {
                try {
                    ssmState.close();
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
     * Output of a Mamba-2 forward pass containing both the output sequence and
     * the updated {@link State}.
     *
     * @param output sequence output tensor matching input shape.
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
     * Fluent configuration builder for {@link Mamba2Layer}.
     */
    public static final class Options {
        private final int modelDim;
        private int stateSize = 64;
        private int convKernel = 4;
        private int expand = 2;
        private int headDim = 64;
        private int numGroups = 1;
        private int chunkSize = 64;
        private boolean bias = false;
        private boolean convBias = true;
        private boolean rmsNorm = true;
        private double rmsNormEps = 1e-5;
        private boolean batchFirst = true;
        private Device device;
        private ScalarType dtype;

        /**
         * Constructor.
         *
         * @param modelDim input and output model dimension {@code D}.
         */
        public Options(int modelDim) {
            this.modelDim = modelDim;
        }

        /**
         * Sets the SSM state dimension {@code N} (default: 64).
         *
         * @param stateSize positive SSM state dimension.
         * @return this options object.
         */
        public Options stateSize(int stateSize) {
            this.stateSize = stateSize;
            return this;
        }

        /**
         * Sets the short causal depthwise convolution kernel width {@code K} (default: 4).
         *
         * @param convKernel positive kernel width.
         * @return this options object.
         */
        public Options convKernel(int convKernel) {
            this.convKernel = convKernel;
            return this;
        }

        /**
         * Sets the inner expansion factor {@code E} such that {@code dInner = E * modelDim}
         * (default: 2).
         *
         * @param expand positive expansion factor.
         * @return this options object.
         */
        public Options expand(int expand) {
            this.expand = expand;
            return this;
        }

        /**
         * Sets the per-head dimension {@code P} such that {@code numHeads = dInner / P}
         * (default: 64). Must divide {@code expand * modelDim} evenly.
         *
         * @param headDim positive head dimension.
         * @return this options object.
         */
        public Options headDim(int headDim) {
            this.headDim = headDim;
            return this;
        }

        /**
         * Sets the number of {@code B}/{@code C} projection groups {@code G} (default: 1).
         * Must divide {@code numHeads} evenly.
         *
         * @param numGroups positive group count.
         * @return this options object.
         */
        public Options numGroups(int numGroups) {
            this.numGroups = numGroups;
            return this;
        }

        /**
         * Sets the SSD chunk size {@code Q} (default: 64).
         *
         * @param chunkSize positive chunk size.
         * @return this options object.
         */
        public Options chunkSize(int chunkSize) {
            this.chunkSize = chunkSize;
            return this;
        }

        /**
         * Sets whether {@code in_proj} and {@code out_proj} include bias terms
         * (default: {@code false}).
         *
         * @param bias {@code true} to include linear projection biases.
         * @return this options object.
         */
        public Options bias(boolean bias) {
            this.bias = bias;
            return this;
        }

        /**
         * Sets whether the short causal depthwise {@code conv1d} includes a bias term
         * (default: {@code true}).
         *
         * @param convBias {@code true} to include convolution bias.
         * @return this options object.
         */
        public Options convBias(boolean convBias) {
            this.convBias = convBias;
            return this;
        }

        /**
         * Sets whether to apply gated RMSNorm before {@code out_proj} (default: {@code true}).
         *
         * @param rmsNorm {@code true} for {@code RMSNorm(Y) * SiLU(z)}, {@code false} for {@code Y * SiLU(z)}.
         * @return this options object.
         */
        public Options rmsNorm(boolean rmsNorm) {
            this.rmsNorm = rmsNorm;
            return this;
        }

        /**
         * Sets the RMSNorm stability epsilon (default: {@code 1e-5}).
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
         * Returns the model dimension {@code D}.
         * @return the model dimension.
         */
        public int modelDim() { return modelDim; }

        /**
         * Returns the SSM state size {@code N}.
         * @return the state size.
         */
        public int stateSize() { return stateSize; }

        /**
         * Returns the causal conv kernel size {@code K}.
         * @return the kernel size.
         */
        public int convKernel() { return convKernel; }

        /**
         * Returns the inner expansion factor {@code E}.
         * @return the expansion factor.
         */
        public int expand() { return expand; }

        /**
         * Returns the head dimension {@code P}.
         * @return the head dimension.
         */
        public int headDim() { return headDim; }

        /**
         * Returns the number of B/C groups {@code G}.
         * @return the group count.
         */
        public int numGroups() { return numGroups; }

        /**
         * Returns the SSD chunk size {@code Q}.
         * @return the chunk size.
         */
        public int chunkSize() { return chunkSize; }

        /**
         * Returns whether linear biases are enabled.
         * @return {@code true} if enabled.
         */
        public boolean bias() { return bias; }

        /**
         * Returns whether conv1d bias is enabled.
         * @return {@code true} if enabled.
         */
        public boolean convBias() { return convBias; }

        /**
         * Returns whether gated RMSNorm is enabled.
         * @return {@code true} if enabled.
         */
        public boolean rmsNorm() { return rmsNorm; }

        /**
         * Returns the RMSNorm epsilon.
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
            if (stateSize <= 0) {
                throw new IllegalArgumentException("stateSize must be positive: " + stateSize);
            }
            if (convKernel <= 0) {
                throw new IllegalArgumentException("convKernel must be positive: " + convKernel);
            }
            if (expand <= 0) {
                throw new IllegalArgumentException("expand must be positive: " + expand);
            }
            if (headDim <= 0) {
                throw new IllegalArgumentException("headDim must be positive: " + headDim);
            }
            long dInnerLong = (long) expand * modelDim;
            if (dInnerLong > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("expand * modelDim overflows int: " + dInnerLong);
            }
            int dInner = (int) dInnerLong;
            if ((dInner % headDim) != 0) {
                throw new IllegalArgumentException(
                        "dInner (expand * modelDim = " + dInner + ") must be divisible by headDim (" + headDim + ")");
            }
            int numHeads = dInner / headDim;
            if (numGroups <= 0 || (numHeads % numGroups) != 0) {
                throw new IllegalArgumentException(
                        "numGroups (" + numGroups + ") must be positive and divide numHeads (" + numHeads + ")");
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
    private final int stateSize;
    private final int convKernel;
    private final int expand;
    private final int dInner;
    private final int headDim;
    private final int numHeads;
    private final int numGroups;
    private final int chunkSize;
    private final int convDim;
    private final boolean bias;
    private final boolean convBias;
    private final boolean rmsNorm;
    private final double rmsNormEps;
    private final boolean batchFirst;

    private final LinearLayer inProj;
    private final Conv1dLayer conv1d;
    private final LinearLayer outProj;

    /**
     * Creates a new fluent {@link Options} builder for {@link Mamba2Layer}.
     *
     * @param modelDim input and output model dimension {@code D}.
     * @return a new {@link Options} instance.
     */
    public static Options options(int modelDim) {
        return new Options(modelDim);
    }

    /**
     * Creates a Mamba-2 layer with default options ({@code stateSize=64}, {@code convKernel=4},
     * {@code expand=2}, {@code headDim=64}, {@code numGroups=1}, {@code chunkSize=64}).
     *
     * @param modelDim input and output model dimension {@code D}
     *                 ({@code 2 * modelDim} must be divisible by 64).
     */
    public Mamba2Layer(int modelDim) {
        this(options(modelDim));
    }

    /**
     * Creates a Mamba-2 layer from the given {@link Options}.
     *
     * @param options layer configuration options.
     */
    public Mamba2Layer(Options options) {
        super("Mamba2");
        Objects.requireNonNull(options, "options");
        options.validate();

        this.modelDim = options.modelDim();
        this.stateSize = options.stateSize();
        this.convKernel = options.convKernel();
        this.expand = options.expand();
        this.dInner = expand * modelDim;
        this.headDim = options.headDim();
        this.numHeads = dInner / headDim;
        this.numGroups = options.numGroups();
        this.chunkSize = options.chunkSize();
        this.convDim = dInner + 2 * numGroups * stateSize;
        this.bias = options.bias();
        this.convBias = options.convBias();
        this.rmsNorm = options.rmsNorm();
        this.rmsNormEps = options.rmsNormEps();
        this.batchFirst = options.batchFirst();

        int inProjDim = 2 * dInner + 2 * numGroups * stateSize + numHeads;
        this.inProj = new LinearLayer(modelDim, inProjDim, bias);
        this.conv1d = Conv1dLayer.causal(convDim, convDim, convKernel, 1, convDim, convBias);
        this.outProj = new LinearLayer(dInner, modelDim, bias);

        add("in_proj", inProj);
        add("conv1d", conv1d);
        add("out_proj", outProj);

        // Register standalone learnable parameters:
        // a_log ~ log(U(1, 16)), dt_bias = inv_softplus(exp(U(log(0.001), log(0.1)))), d_skip = 1
        registerParameter("a_log", initALog(numHeads));
        registerParameter("dt_bias", initDtBias(numHeads));
        registerParameter("d_skip", Tensor.ones(numHeads));
        if (rmsNorm) {
            registerParameter("norm_weight", Tensor.ones(dInner));
        }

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

    private static Tensor initDtBias(int numHeads) {
        double logMin = Math.log(0.001);
        double logMax = Math.log(0.1);
        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor dt = Tensor.rand(numHeads).mul(logMax - logMin).add(logMin).exp();
            Tensor oneMinus = dt.neg().exp().neg().add(1.0).clamp(1e-6, 1.0);
            // Exact inverse of softplus(x) = log(1 + exp(x)): x = dt + log(1 - exp(-dt))
            Tensor res = dt.add(oneMinus.log());
            res.promoteToParent();
            return res;
        } finally {
            Tensor.pop();
        }
    }

    @Override
    public Mamba2Layer to(Device device) {
        Objects.requireNonNull(device, "device");
        super.to(device);
        return this;
    }

    @Override
    public Mamba2Layer to(Device device, ScalarType dtype) {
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
     *             {@code "d_skip"}, {@code "norm_weight"}, {@code "in_proj.weight"}).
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
        try (Tensor w = inProj.weight()) {
            dev = w.device();
            dt = w.dtype();
        }
        ScalarType stateDtype = (dt == ScalarType.Double) ? ScalarType.Double : ScalarType.Float;
        Tensor cState = Tensor.zeros(
                new Tensor.Options().device(dev).dtype(dt), batchSize, convDim, convKernel - 1);
        try {
            Tensor sState = Tensor.zeros(
                    new Tensor.Options().device(dev).dtype(stateDtype),
                    batchSize, numHeads, headDim, stateSize);
            return new State(cState, sState);
        } catch (RuntimeException | Error e) {
            cState.close();
            throw e;
        }
    }

    /**
     * Stateless sequence forward pass with zero initial state, returning only the
     * output sequence tensor. Works directly inside {@link SequentialBlock}.
     *
     * @param input 2D {@code (L, modelDim)} or 3D {@code (N, L, modelDim)} / {@code (L, N, modelDim)} input.
     * @return the output sequence tensor matching {@code input}'s shape.
     */
    @Override
    public Tensor forward(Tensor input) {
        return forwardInternal(input, null, false).output();
    }

    /**
     * Forward pass with zero initial state, returning both the output sequence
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
     * {@code initialState}). Automatically dispatches to the {@code O(1)} recurrent
     * step when {@code L == 1} and the 4-step chunked SSD algorithm when {@code L > 1}.
     *
     * @param input        2D {@code (L, modelDim)} or 3D input sequence tensor.
     * @param initialState optional prior {@link State} (may be {@code null}).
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
                    "Mamba2Layer input must be 2D or 3D, got " + ndim + "D");
        }
        boolean isBatched = (ndim == 3);
        long featDim = input.size(ndim - 1);
        if (featDim != modelDim) {
            throw new IllegalArgumentException(
                    "Mamba2Layer expected input feature size " + modelDim + ", got " + featDim);
        }

        Tensor prevConv = initialState != null ? initialState.convState() : null;
        Tensor prevSsm = initialState != null ? initialState.ssmState() : null;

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
                        "Mamba2Layer sequence length must be positive, got " + seqLen);
            }
            Device dev = x.device();
            ScalarType origDtype = x.dtype();

            validateStateShapes(prevConv, prevSsm, batch);

            // 1. Fused input projection: [z (dInner), xBC (convDim), dtRaw (numHeads)]
            Tensor proj = inProj.forward(x);
            Tensor z = proj.narrow(2, 0, dInner);
            Tensor xBC = proj.narrow(2, dInner, convDim);
            Tensor dtRaw = proj.narrow(2, (long) dInner + convDim, numHeads);

            // 2. Short causal depthwise Conv1d + SiLU on xBC
            Tensor[] convRes = applyCausalConv(xBC, prevConv, batch, seqLen, dev, origDtype, needState);
            Tensor xbcConv = convRes[0];   // [B, L, convDim]
            Tensor nextConv = convRes[1];

            int gn = numGroups * stateSize;
            Tensor xStream = xbcConv.narrow(2, 0, dInner).reshape(batch, seqLen, numHeads, headDim);
            Tensor bStream = xbcConv.narrow(2, dInner, gn).reshape(batch, seqLen, numGroups, stateSize);
            Tensor cStream = xbcConv.narrow(2, (long) dInner + gn, gn).reshape(batch, seqLen, numGroups, stateSize);

            if (numGroups != numHeads) {
                int rep = numHeads / numGroups;
                bStream = repeatGroups(bStream, rep);
                cStream = repeatGroups(cStream, rep);
            }

            // 3. Discretization in >= float32 precision
            ScalarType scanDtype = (origDtype == ScalarType.Double) ? ScalarType.Double : ScalarType.Float;
            Tensor xScan = (xStream.dtype() == scanDtype) ? xStream : xStream.to(scanDtype);
            Tensor bScan = (bStream.dtype() == scanDtype) ? bStream : bStream.to(scanDtype);
            Tensor cScan = (cStream.dtype() == scanDtype) ? cStream : cStream.to(scanDtype);
            Tensor dtRawScan = (dtRaw.dtype() == scanDtype) ? dtRaw : dtRaw.to(scanDtype);

            Tensor aLog = Native.moduleParameter(module, "a_log");
            Tensor dtBias = Native.moduleParameter(module, "dt_bias");
            Tensor dSkip = Native.moduleParameter(module, "d_skip");
            Tensor aLogScan = (aLog.dtype() == scanDtype) ? aLog : aLog.to(scanDtype);
            Tensor dtBiasScan = (dtBias.dtype() == scanDtype) ? dtBias : dtBias.to(scanDtype);
            Tensor dSkipScan = (dSkip.dtype() == scanDtype) ? dSkip : dSkip.to(scanDtype);

            // Delta_t = softplus(dt_raw + dt_bias) > 0, a_t = -exp(A_log) * Delta_t <= 0
            Tensor dt = dtRawScan.add(dtBiasScan).softplus();             // [B, L, H]
            Tensor a = aLogScan.exp().neg().mul(dt);                      // [B, L, H]
            Tensor xBar = xScan.mul(dt.unsqueeze(-1));                    // [B, L, H, P]

            Tensor sInit = prevSsm != null
                    ? (prevSsm.dtype() == scanDtype ? prevSsm : prevSsm.to(scanDtype))
                    : Tensor.zeros(new Tensor.Options().device(dev).dtype(scanDtype),
                            batch, numHeads, headDim, stateSize);

            // 4. Dual dispatch: O(1) direct step when L == 1, 4-step chunked SSD when L > 1
            Tensor[] ssmRes;
            if (seqLen == 1) {
                ssmRes = stepSsm(xBar, bScan, cScan, a, sInit);
            } else {
                ssmRes = chunkedSsd(xBar, bScan, cScan, a, sInit, batch, seqLen, dev, scanDtype);
            }

            Tensor ySsm = ssmRes[0];    // [B, L, H, P]
            Tensor sFinal = ssmRes[1];  // [B, H, P, N]

            // Skip connection: Y = Y_ssm + D_skip * X
            Tensor yTotal = ySsm.add(xScan.mul(dSkipScan.reshape(1, 1, numHeads, 1)))
                    .reshape(batch, seqLen, dInner);

            // Gated RMSNorm (RMSNorm(Y) * SiLU(z)) or plain gating (Y * SiLU(z))
            Tensor zScan = (z.dtype() == scanDtype) ? z : z.to(scanDtype);
            Tensor yGated;
            if (rmsNorm) {
                Tensor normWeight = Native.moduleParameter(module, "norm_weight");
                Tensor wScan = (normWeight.dtype() == scanDtype) ? normWeight : normWeight.to(scanDtype);
                Tensor invRms = yTotal.mul(yTotal).mean(-1, true).add(rmsNormEps).rsqrt();
                yGated = yTotal.mul(invRms).mul(wScan).mul(zScan.silu());
            } else {
                yGated = yTotal.mul(zScan.silu());
            }
            Tensor yPreProj = (origDtype == scanDtype) ? yGated : yGated.to(origDtype);
            Tensor yOut = outProj.forward(yPreProj);

            Tensor finalOut;
            if (!isBatched) {
                finalOut = yOut.squeeze(0);
            } else if (batchFirst) {
                finalOut = yOut;
            } else {
                finalOut = yOut.transpose(0, 1).contiguous();
            }

            finalOut.promoteToParent();
            if (!needState) {
                return new Output(finalOut, null);
            }
            if (nextConv != null) {
                nextConv = nextConv.contiguous();
                nextConv.promoteToParent();
            }
            if (sFinal != null) {
                sFinal = sFinal.contiguous();
                sFinal.promoteToParent();
            }
            return new Output(finalOut, new State(nextConv, sFinal));
        } finally {
            Tensor.pop();
        }
    }

    private void validateStateShapes(Tensor prevConv, Tensor prevSsm, long batch) {
        if (prevConv != null) {
            if (prevConv.dim() != 3
                    || prevConv.size(0) != batch
                    || prevConv.size(1) != convDim
                    || prevConv.size(2) != convKernel - 1) {
                throw new IllegalArgumentException(
                        "convState must have shape (" + batch + ", " + convDim + ", " + (convKernel - 1) + ")");
            }
        }
        if (prevSsm != null) {
            if (prevSsm.dim() != 4
                    || prevSsm.size(0) != batch
                    || prevSsm.size(1) != numHeads
                    || prevSsm.size(2) != headDim
                    || prevSsm.size(3) != stateSize) {
                throw new IllegalArgumentException(
                        "ssmState must have shape (" + batch + ", " + numHeads
                                + ", " + headDim + ", " + stateSize + ")");
            }
        }
    }

    private Tensor[] applyCausalConv(
            Tensor xBC, Tensor prevConv,
            long batch, long seqLen, Device dev, ScalarType origDtype, boolean needState) {
        Tensor xbcT = xBC.transpose(1, 2); // [B, convDim, L]
        int stateLen = convKernel - 1;
        Tensor convOut;
        Tensor nextConv = null;

        if (stateLen == 0) {
            convOut = conv1d.forward(xbcT).silu();
            if (needState) {
                nextConv = Tensor.zeros(new Tensor.Options().device(dev).dtype(origDtype),
                        batch, convDim, 0);
            }
        } else if (seqLen == 1) {
            Tensor cPrev = prevConv != null
                    ? (prevConv.dtype() == origDtype ? prevConv : prevConv.to(origDtype))
                    : null;
            Conv1dLayer.StepOutput stepOut = conv1d.step(xbcT, cPrev);
            convOut = stepOut.output().silu();
            nextConv = needState ? stepOut.nextState() : null;
        } else if (prevConv == null) {
            convOut = conv1d.forward(xbcT).silu();
            if (needState) {
                if (seqLen >= stateLen) {
                    nextConv = xbcT.narrow(2, seqLen - stateLen, stateLen).contiguous();
                } else {
                    nextConv = xbcT.pad(new long[]{stateLen - seqLen, 0}, 0.0);
                }
            }
        } else {
            Tensor cPrev = (prevConv.dtype() == origDtype) ? prevConv : prevConv.to(origDtype);
            Tensor window = Tensor.cat(2, cPrev, xbcT); // [B, convDim, stateLen + L]
            convOut = conv1d.forwardUnpadded(window).silu();
            if (needState) {
                nextConv = window.narrow(2, seqLen, stateLen).contiguous();
            }
        }
        return new Tensor[]{convOut.transpose(1, 2), nextConv};
    }

    /** Direct O(1) recurrent SSM step for L == 1 (autograd-safe). */
    private Tensor[] stepSsm(Tensor xBar, Tensor bStream, Tensor cStream, Tensor a, Tensor sPrev) {
        // xBar: [B, 1, H, P], bStream/cStream: [B, 1, H, N], a: [B, 1, H], sPrev: [B, H, P, N]
        Tensor xBar0 = xBar.squeeze(1);                 // [B, H, P]
        Tensor b0 = bStream.squeeze(1);                 // [B, H, N]
        Tensor c0 = cStream.squeeze(1);                 // [B, H, N]
        Tensor dA = a.squeeze(1).exp().unsqueeze(-1).unsqueeze(-1); // [B, H, 1, 1]

        // S_t = exp(a_t) * S_(t-1) + xBar_t (x) B_t
        Tensor sNext = sPrev.mul(dA).add(xBar0.unsqueeze(-1).mul(b0.unsqueeze(-2))); // [B, H, P, N]
        // y_t = S_t C_t
        Tensor y0 = sNext.matmul(c0.unsqueeze(-1)).squeeze(-1);                      // [B, H, P]
        return new Tensor[]{y0.unsqueeze(1), sNext};
    }

    /**
     * 4-step chunked Structured State Space Duality (SSD) algorithm for {@code L > 1}.
     * Zero-pads tail after discretization so padded steps have {@code a = 0, xBar = 0, B = 0, C = 0}
     * (leaving {@code sFinal} mathematically identical to step {@code L - 1}).
     */
    private Tensor[] chunkedSsd(
            Tensor xBar, Tensor bStream, Tensor cStream, Tensor a, Tensor sInit,
            long batch, long seqLen, Device dev, ScalarType scanDtype) {
        // Transpose to [B, H, L, *]
        Tensor xBarBH = xBar.transpose(1, 2);     // [B, H, L, P]
        Tensor bBH = bStream.transpose(1, 2);     // [B, H, L, N]
        Tensor cBH = cStream.transpose(1, 2);     // [B, H, L, N]
        Tensor aBH = a.transpose(1, 2);           // [B, H, L]

        int q = (int) Math.min(chunkSize, seqLen);
        long numChunks = (seqLen + q - 1) / q;
        long paddedLen = numChunks * q;
        long padAmt = paddedLen - seqLen;

        Tensor xBarPad = padAmt > 0 ? xBarBH.pad(new long[]{0, 0, 0, padAmt}, 0.0) : xBarBH;
        Tensor bPad = padAmt > 0 ? bBH.pad(new long[]{0, 0, 0, padAmt}, 0.0) : bBH;
        Tensor cPad = padAmt > 0 ? cBH.pad(new long[]{0, 0, 0, padAmt}, 0.0) : cBH;
        Tensor aPad = padAmt > 0 ? aBH.pad(new long[]{0, padAmt}, 0.0) : aBH;

        // Reshape into [B, H, Nc, Q, *]
        Tensor xBarC = xBarPad.reshape(batch, numHeads, numChunks, q, headDim);
        Tensor bC = bPad.reshape(batch, numHeads, numChunks, q, stateSize);
        Tensor cC = cPad.reshape(batch, numHeads, numChunks, q, stateSize);
        Tensor aC = aPad.reshape(batch, numHeads, numChunks, q);

        // Step 1: Intra-chunk diagonal blocks
        Tensor aCs = aC.cumsum(-1); // [B, H, Nc, Q]
        Tensor aDiff = aCs.unsqueeze(-1).sub(aCs.unsqueeze(-2)); // [B, H, Nc, Q, Q]
        // Mask BEFORE exp to prevent exp(+huge) * 0 = NaN
        Tensor lIntra = aDiff.tril(0).exp().tril(0);             // [B, H, Nc, Q, Q]
        Tensor cb = cC.matmul(bC.transpose(-2, -1));             // [B, H, Nc, Q, Q]
        Tensor yDiag = cb.mul(lIntra).matmul(xBarC);             // [B, H, Nc, Q, P]

        // Step 2: Intra-chunk end states S_chunk [B, H, Nc, P, N]
        Tensor aEnd = aCs.narrow(-1, q - 1, 1);                  // [B, H, Nc, 1]
        Tensor decayToEnd = aEnd.sub(aCs).exp();                 // [B, H, Nc, Q]
        Tensor xBarDecayed = xBarC.mul(decayToEnd.unsqueeze(-1)); // [B, H, Nc, Q, P]
        Tensor sChunk = xBarDecayed.transpose(-2, -1).matmul(bC); // [B, H, Nc, P, N]

        // Step 3: Inter-chunk state scan
        Tensor chunkDecays = aEnd.squeeze(-1);                   // [B, H, Nc]
        Tensor sPrev;
        Tensor sFinal;
        if (numChunks <= PARALLEL_INTER_CHUNK_LIMIT) {
            Tensor sInitUn = sInit.unsqueeze(2);                 // [B, H, 1, P, N]
            Tensor states = Tensor.cat(2, sInitUn, sChunk);      // [B, H, Nc + 1, P, N]
            Tensor zeroDecay = Tensor.zeros(
                    new Tensor.Options().device(dev).dtype(scanDtype), batch, numHeads, 1);
            Tensor d = Tensor.cat(2, zeroDecay, chunkDecays);    // [B, H, Nc + 1]
            Tensor dCs = d.cumsum(-1);                           // [B, H, Nc + 1]
            Tensor dDiff = dCs.unsqueeze(-1).sub(dCs.unsqueeze(-2)); // [B, H, Nc + 1, Nc + 1]
            Tensor lInter = dDiff.tril(0).exp().tril(0);         // [B, H, Nc + 1, Nc + 1]

            Tensor statesFlat = states.reshape(batch, numHeads, numChunks + 1, (long) headDim * stateSize);
            Tensor sAll = lInter.matmul(statesFlat)
                    .reshape(batch, numHeads, numChunks + 1, headDim, stateSize);
            sPrev = sAll.narrow(2, 0, numChunks);                // [B, H, Nc, P, N]
            sFinal = sAll.narrow(2, numChunks, 1).squeeze(2).copy(); // compact [B, H, P, N]; releases sAll storage
        } else {
            // O(L) memory sequential fallback for ultra-long sequences (Nc > 1024)
            Tensor[] prevList = new Tensor[(int) numChunks];
            Tensor cur = sInit;
            for (int idx = 0; idx < numChunks; idx++) {
                prevList[idx] = cur;
                Tensor dec = chunkDecays.narrow(2, idx, 1).exp().unsqueeze(-1); // [B, H, 1, 1]
                Tensor sc = sChunk.narrow(2, idx, 1).squeeze(2);                // [B, H, P, N]
                cur = cur.mul(dec).add(sc);
            }
            sPrev = Tensor.stack(2, prevList);
            sFinal = cur;
        }

        // Step 4: State-to-output off-diagonal blocks
        Tensor cDecayed = cC.mul(aCs.exp().unsqueeze(-1));               // [B, H, Nc, Q, N]
        Tensor yOff = cDecayed.matmul(sPrev.transpose(-2, -1));          // [B, H, Nc, Q, P]

        Tensor yPadBH = yDiag.add(yOff).reshape(batch, numHeads, paddedLen, headDim);
        Tensor yBH = padAmt > 0 ? yPadBH.narrow(2, 0, seqLen) : yPadBH;
        Tensor yBLHP = yBH.transpose(1, 2);                              // [B, L, H, P]
        return new Tensor[]{yBLHP, sFinal};
    }

    private static Tensor repeatGroups(Tensor x, int rep) {
        long[] s = x.shape(); // [B, L, G, N]
        return x.unsqueeze(3)
                .expand(s[0], s[1], s[2], rep, s[3])
                .reshape(s[0], s[1], s[2] * rep, s[3]);
    }

    /**
     * Returns the model dimension {@code D}.
     * @return the model dimension.
     */
    public int modelDim() { return modelDim; }

    /**
     * Returns the SSM state size {@code N}.
     * @return the state size.
     */
    public int stateSize() { return stateSize; }

    /**
     * Returns the short causal conv kernel size {@code K}.
     * @return the kernel size.
     */
    public int convKernel() { return convKernel; }

    /**
     * Returns the inner expansion factor {@code E}.
     * @return the expansion factor.
     */
    public int expand() { return expand; }

    /**
     * Returns the expanded inner dimension {@code E * D}.
     * @return the inner dimension.
     */
    public int innerDim() { return dInner; }

    /**
     * Returns the head dimension {@code P}.
     * @return the head dimension.
     */
    public int headDim() { return headDim; }

    /**
     * Returns the number of SSM heads {@code H = dInner / P}.
     * @return the number of heads.
     */
    public int numHeads() { return numHeads; }

    /**
     * Returns the number of B/C projection groups {@code G}.
     * @return the group count.
     */
    public int numGroups() { return numGroups; }

    /**
     * Returns the SSD chunk size {@code Q}.
     * @return the chunk size.
     */
    public int chunkSize() { return chunkSize; }

    /**
     * Returns {@code true} if linear projections include biases.
     * @return {@code true} if enabled.
     */
    public boolean hasBias() { return bias; }

    /**
     * Returns {@code true} if the causal conv1d includes bias.
     * @return {@code true} if enabled.
     */
    public boolean hasConvBias() { return convBias; }

    /**
     * Returns {@code true} if gated RMSNorm is enabled.
     * @return {@code true} if enabled.
     */
    public boolean hasRmsNorm() { return rmsNorm; }

    /**
     * Returns the RMSNorm stability epsilon.
     * @return the epsilon.
     */
    public double rmsNormEps() { return rmsNormEps; }

    /**
     * Returns {@code true} if 3D inputs/outputs use batch-first layout.
     * @return {@code true} if batch-first.
     */
    public boolean isBatchFirst() { return batchFirst; }
}
