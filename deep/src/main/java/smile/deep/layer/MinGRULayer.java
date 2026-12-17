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

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * Minimal Gated Recurrent Unit (MinGRU — Feng et al., 2024) sequence layer.
 *
 * <p>By removing the hidden-state dependency from the update gate, each layer
 * reduces to a time-varying linear recurrence:
 * <pre>{@code
 * [k_t, tilde_x_t] = W_proj x_t + b_proj
 * z_t = sigmoid(k_t)
 * h_t = (1 - z_t) * h_(t-1) + z_t * g(tilde_x_t)
 * }</pre>
 * where {@code g(u) = u + 0.5} for {@code u >= 0} and {@code sigmoid(u)} for
 * {@code u < 0} is strictly positive and continuous at {@code 0}.
 *
 * <p>Dual execution:
 * <ul>
 *   <li><b>Parallel scan ({@code L > 1}):</b> exact linear-{@code h_0}
 *       log-space prefix scan in float32 (or float64 for Double inputs) using
 *       {@link Tensor#cumsum(long)} and {@link Tensor#logcumsumexp(long)}:
 *       {@code h_t = exp(A_t + logcumsumexp(log b - A)_t) + exp(A_t) * h_0},
 *       eliminating {@code log(0) = -inf} and {@code NaN} gradients for zero or
 *       negative initial hidden states {@code h_0}.</li>
 *   <li><b>Streaming step ({@code L == 1}):</b> bypasses prefix-scan ops and
 *       evaluates the 3-op {@code O(1)} direct recurrence.</li>
 * </ul>
 *
 * <p>Registered submodules per layer {@code k} and direction {@code d}
 * ({@code ""} or {@code "_reverse"}):
 * <ul>
 *   <li>{@code proj_l{k}{d}}: {@link LinearLayer} mapping {@code layerIn -> 2 * expandedHiddenSize}.</li>
 *   <li>{@code out_l{k}{d}}: {@link LinearLayer} mapping {@code expandedHiddenSize -> hiddenSize}
 *       (registered only when {@code expansionFactor > 1.0}).</li>
 * </ul>
 *
 * @author Haifeng Li
 */
public class MinGRULayer extends LayerBlock {
    private static final Logger logger = LoggerFactory.getLogger(MinGRULayer.class);

    /**
     * Output of a MinGRU forward pass containing both the sequence output and
     * the final hidden state for every layer and direction.
     *
     * @param output sequence output tensor:
     *               {@code (L, D * hiddenSize)} unbatched,
     *               {@code (L, N, D * hiddenSize)} when {@code batchFirst=false}, or
     *               {@code (N, L, D * hiddenSize)} when {@code batchFirst=true}.
     * @param hidden final hidden state tensor {@code h_n}:
     *               {@code (D * numLayers, expandedHiddenSize)} unbatched, or
     *               {@code (D * numLayers, N, expandedHiddenSize)} batched.
     */
    public record Output(Tensor output, Tensor hidden) implements AutoCloseable {
        /**
         * Promotes both tensors from the current {@link AutoScope} to its parent scope.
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
     * Fluent configuration builder mirroring {@link GRULayer.Options} with an
     * optional MinGRU hidden-width {@code expansionFactor}.
     */
    public static final class Options {
        private final int inputSize;
        private final int hiddenSize;
        private int numLayers = 1;
        private boolean bias = true;
        private boolean batchFirst = false;
        private double dropout = 0.0;
        private boolean bidirectional = false;
        private double expansionFactor = 1.0;
        private Device device;
        private ScalarType dtype;

        /**
         * Constructor.
         *
         * @param inputSize  number of expected features in input {@code x}.
         * @param hiddenSize number of output features per direction.
         */
        public Options(int inputSize, int hiddenSize) {
            this.inputSize = inputSize;
            this.hiddenSize = hiddenSize;
        }

        /**
         * Sets the number of stacked recurrent layers (default: 1).
         *
         * @param numLayers number of layers ({@code > 0}).
         * @return this options object.
         */
        public Options numLayers(int numLayers) {
            this.numLayers = numLayers;
            return this;
        }

        /**
         * Sets whether linear projections include learnable bias terms (default: {@code true}).
         *
         * @param bias {@code true} to include biases.
         * @return this options object.
         */
        public Options bias(boolean bias) {
            this.bias = bias;
            return this;
        }

        /**
         * Sets whether 3D inputs and outputs use {@code (N, L, H)} layout instead of
         * {@code (L, N, H)} (default: {@code false}, matching {@link GRULayer}).
         *
         * @param batchFirst {@code true} for batch-first layout.
         * @return this options object.
         */
        public Options batchFirst(boolean batchFirst) {
            this.batchFirst = batchFirst;
            return this;
        }

        /**
         * Sets inter-layer dropout probability applied between stacked layers
         * during training (default: 0.0).
         *
         * @param dropout dropout probability in {@code [0.0, 1.0]}.
         * @return this options object.
         */
        public Options dropout(double dropout) {
            this.dropout = dropout;
            return this;
        }

        /**
         * Sets whether the MinGRU is bidirectional (default: {@code false}).
         *
         * @param bidirectional {@code true} for bidirectional processing.
         * @return this options object.
         */
        public Options bidirectional(boolean bidirectional) {
            this.bidirectional = bidirectional;
            return this;
        }

        /**
         * Sets the internal hidden-state expansion factor (default: {@code 1.0}).
         * When {@code factor > 1.0}, the recurrence operates in width
         * {@code floor(factor * hiddenSize)} and projects back to {@code hiddenSize}.
         *
         * @param factor expansion factor ({@code >= 1.0}).
         * @return this options object.
         */
        public Options expansionFactor(double factor) {
            this.expansionFactor = factor;
            return this;
        }

        /**
         * Sets the initial compute device for parameters.
         *
         * @param device target device, or {@code null} for default CPU.
         * @return this options object.
         */
        public Options device(Device device) {
            this.device = device;
            return this;
        }

        /**
         * Sets the initial floating-point data type for parameters.
         *
         * @param dtype target scalar type, or {@code null} for default float32.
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
        public int inputSize() { return inputSize; }

        /**
         * Returns the hidden output size per direction.
         * @return the hidden size.
         */
        public int hiddenSize() { return hiddenSize; }

        /**
         * Returns the number of stacked layers.
         * @return the number of layers.
         */
        public int numLayers() { return numLayers; }

        /**
         * Returns whether projection biases are enabled.
         * @return {@code true} if biases are enabled.
         */
        public boolean bias() { return bias; }

        /**
         * Returns whether batch-first layout is enabled.
         * @return {@code true} for {@code (N, L, H)} layout.
         */
        public boolean batchFirst() { return batchFirst; }

        /**
         * Returns the inter-layer dropout probability.
         * @return the dropout probability.
         */
        public double dropout() { return dropout; }

        /**
         * Returns whether the layer is bidirectional.
         * @return {@code true} if bidirectional.
         */
        public boolean bidirectional() { return bidirectional; }

        /**
         * Returns the internal hidden-state expansion factor.
         * @return the expansion factor.
         */
        public double expansionFactor() { return expansionFactor; }

        /**
         * Returns the initial device, or {@code null} for default CPU.
         * @return the initial device.
         */
        public Device device() { return device; }

        /**
         * Returns the initial scalar type, or {@code null} for default float32.
         * @return the initial scalar type.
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
            if (!Double.isFinite(expansionFactor) || expansionFactor < 1.0) {
                throw new IllegalArgumentException(
                        "expansionFactor must be finite and >= 1.0, but got " + expansionFactor);
            }
            long expanded = (long) Math.floor(expansionFactor * hiddenSize);
            if (expanded <= 0 || expanded * 2L > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(
                        "expanded hidden size out of range: " + expanded);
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
    private final int expandedHiddenSize;
    private final int numLayers;
    private final boolean bias;
    private final boolean batchFirst;
    private final double dropout;
    private final boolean bidirectional;
    private final double expansionFactor;

    private final LinearLayer[] projLayers;
    private final LinearLayer[] outLayers;

    /**
     * Creates a new fluent {@link Options} builder.
     *
     * @param inputSize  number of expected features in input {@code x}.
     * @param hiddenSize number of features in hidden state {@code h}.
     * @return a new {@link Options} instance.
     */
    public static Options options(int inputSize, int hiddenSize) {
        return new Options(inputSize, hiddenSize);
    }

    /**
     * Creates a single-layer unidirectional MinGRU with bias enabled and
     * {@code (L, N, H_in)} batch layout.
     *
     * @param inputSize  number of expected features in input {@code x}.
     * @param hiddenSize number of features in hidden state {@code h}.
     */
    public MinGRULayer(int inputSize, int hiddenSize) {
        this(options(inputSize, hiddenSize));
    }

    /**
     * Creates a multi-layer unidirectional MinGRU with bias enabled and
     * {@code (L, N, H_in)} batch layout.
     *
     * @param inputSize  number of expected features in input {@code x}.
     * @param hiddenSize number of features in hidden state {@code h}.
     * @param numLayers  number of stacked recurrent layers.
     */
    public MinGRULayer(int inputSize, int hiddenSize, int numLayers) {
        this(options(inputSize, hiddenSize).numLayers(numLayers));
    }

    /**
     * Creates a MinGRU layer from the given {@link Options}.
     *
     * @param options configuration options.
     */
    public MinGRULayer(Options options) {
        super("MinGRU");
        Objects.requireNonNull(options, "options");
        options.validate();

        this.inputSize = options.inputSize();
        this.hiddenSize = options.hiddenSize();
        this.numLayers = options.numLayers();
        this.bias = options.bias();
        this.batchFirst = options.batchFirst();
        this.dropout = options.dropout();
        this.bidirectional = options.bidirectional();
        this.expansionFactor = options.expansionFactor();
        this.expandedHiddenSize = expansionFactor > 1.0
                ? (int) Math.floor(expansionFactor * hiddenSize)
                : hiddenSize;

        int numDirs = bidirectional ? 2 : 1;
        int totalSlots = numLayers * numDirs;
        this.projLayers = new LinearLayer[totalSlots];
        this.outLayers = expansionFactor > 1.0 ? new LinearLayer[totalSlots] : null;

        for (int layer = 0; layer < numLayers; layer++) {
            int layerIn = (layer == 0) ? inputSize : hiddenSize * numDirs;
            for (int dir = 0; dir < numDirs; dir++) {
                int slot = layer * numDirs + dir;
                String suffix = dir == 0 ? "_l" + layer : "_l" + layer + "_reverse";
                LinearLayer proj = new LinearLayer(layerIn, 2 * expandedHiddenSize, bias);
                projLayers[slot] = proj;
                add("proj" + suffix, proj);
                if (outLayers != null) {
                    LinearLayer out = new LinearLayer(expandedHiddenSize, hiddenSize, bias);
                    outLayers[slot] = out;
                    add("out" + suffix, out);
                }
            }
        }

        if (options.dtype() != null) {
            Device dev = options.device() != null ? options.device() : Device.CPU();
            to(dev, options.dtype());
        } else if (options.device() != null) {
            to(options.device());
        }
    }

    @Override
    public MinGRULayer to(Device device) {
        Objects.requireNonNull(device, "device");
        super.to(device);
        return this;
    }

    @Override
    public MinGRULayer to(Device device, ScalarType dtype) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(dtype, "dtype");
        super.to(device, dtype);
        return this;
    }

    /**
     * Sequence output only ({@code h_0 = zeros}); works directly inside
     * {@link SequentialBlock}.
     *
     * @param input 2D {@code (L, H_in)} or 3D input sequence tensor.
     * @return the sequence output tensor.
     */
    @Override
    public Tensor forward(Tensor input) {
        return forwardInternal(input, null, false).output();
    }

    /**
     * Sequence output and final hidden state ({@code h_0 = zeros}).
     *
     * @param input 2D {@code (L, H_in)} or 3D input sequence tensor.
     * @return an {@link AutoCloseable} {@link Output} containing {@code (output, hidden)}.
     */
    public Output forwardWithState(Tensor input) {
        return forwardInternal(input, null, true);
    }

    /**
     * Forward pass with optional initial hidden state {@code h_0} (may be
     * {@code null}, zeros, or any real-valued tensor). Never mutates {@code h_0}.
     *
     * <p>Automatically selects the {@code O(1)} direct recurrence when
     * {@code L == 1} and the exact linear-{@code h_0} log-space parallel scan
     * when {@code L > 1}.
     *
     * @param input 2D {@code (L, H_in)} or 3D input sequence tensor.
     * @param h0    optional initial hidden state: {@code (D * numLayers, expandedHiddenSize)}
     *              for 2D input or {@code (D * numLayers, N, expandedHiddenSize)} for 3D input;
     *              may be {@code null}.
     * @return an {@link AutoCloseable} {@link Output} containing {@code (output, hidden)}.
     */
    public Output forward(Tensor input, Tensor h0) {
        return forwardInternal(input, h0, true);
    }

    private Output forwardInternal(Tensor input, Tensor h0, boolean needState) {
        Objects.requireNonNull(input, "input");
        int ndim = input.dim();
        if (ndim != 2 && ndim != 3) {
            throw new IllegalArgumentException(
                    "MinGRULayer input must be 2D (unbatched) or 3D (batched), got " + ndim + "D");
        }
        boolean isBatched = (ndim == 3);
        int numDirs = bidirectional ? 2 : 1;
        int totalSlots = numLayers * numDirs;

        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor x = isBatched
                    ? (batchFirst ? input : input.transpose(0, 1))
                    : input.unsqueeze(0); // [N, L, H_in]

            long batch = x.size(0);
            long seqLen = x.size(1);
            if (seqLen <= 0) {
                throw new IllegalArgumentException("MinGRULayer sequence length must be positive, got " + seqLen);
            }
            if (x.size(2) != inputSize) {
                throw new IllegalArgumentException(
                        "input feature dim must equal inputSize (" + inputSize + "), got " + x.size(2));
            }

            Tensor h0Batched = null;
            if (h0 != null) {
                int expectedHDim = isBatched ? 3 : 2;
                if (h0.dim() != expectedHDim) {
                    throw new IllegalArgumentException(
                            "For " + (isBatched ? "batched 3D" : "unbatched 2D")
                                    + " input, h0 must be " + expectedHDim + "D, got " + h0.dim() + "D");
                }
                h0Batched = isBatched ? h0 : h0.unsqueeze(1);
                if (h0Batched.size(0) != totalSlots
                        || h0Batched.size(1) != batch
                        || h0Batched.size(2) != expandedHiddenSize) {
                    throw new IllegalArgumentException(
                            "h0 must have shape (" + totalSlots + ", "
                                    + (isBatched ? batch + ", " : "") + expandedHiddenSize + ")");
                }
            }

            Tensor[] finalStates = needState ? new Tensor[totalSlots] : null;
            Tensor layerInput = x;

            for (int layer = 0; layer < numLayers; layer++) {
                int fwdSlot = layer * numDirs;
                Tensor h0Fwd = h0Batched == null ? null : h0Batched.narrow(0, fwdSlot, 1).squeeze(0);
                Tensor[] fwdRes = runDirection(layerInput, h0Fwd, seqLen,
                        projLayers[fwdSlot], outLayers == null ? null : outLayers[fwdSlot], needState);
                Tensor layerOut = fwdRes[0];
                if (needState) {
                    finalStates[fwdSlot] = fwdRes[1];
                }

                if (bidirectional) {
                    int revSlot = fwdSlot + 1;
                    Tensor h0Rev = h0Batched == null ? null : h0Batched.narrow(0, revSlot, 1).squeeze(0);
                    Tensor xRev = seqLen == 1 ? layerInput : layerInput.flip(1);
                    Tensor[] revRes = runDirection(xRev, h0Rev, seqLen,
                            projLayers[revSlot], outLayers == null ? null : outLayers[revSlot], needState);
                    Tensor yRev = seqLen == 1 ? revRes[0] : revRes[0].flip(1);
                    layerOut = Tensor.cat(2, layerOut, yRev);
                    if (needState) {
                        finalStates[revSlot] = revRes[1];
                    }
                }

                if (layer < numLayers - 1 && dropout > 0.0 && isTraining()) {
                    layerOut = layerOut.dropout(dropout, true);
                }
                layerInput = layerOut;
            }

            Tensor finalOut;
            if (!isBatched) {
                finalOut = layerInput.squeeze(0);
            } else {
                finalOut = batchFirst ? layerInput : layerInput.transpose(0, 1).contiguous();
            }

            Tensor finalHidden = null;
            if (needState) {
                Tensor stacked = Tensor.stack(0, finalStates);
                finalHidden = isBatched ? stacked : stacked.squeeze(1);
                finalHidden.promoteToParent();
            }
            finalOut.promoteToParent();
            return new Output(finalOut, finalHidden);
        } finally {
            Tensor.pop();
        }
    }

    /**
     * Runs a single unidirectional MinGRU pass on {@code x [N, L, layerIn]}.
     * Returns {@code {y [N, L, hiddenSize], hLast [N, expandedHiddenSize]}}
     * (with {@code hLast == null} when {@code !needState}).
     */
    private Tensor[] runDirection(Tensor x, Tensor h0, long seqLen,
                                  LinearLayer proj, LinearLayer outProj,
                                  boolean needState) {
        Tensor projOut = proj.forward(x); // [N, L, 2 * H_exp]
        Tensor k = projOut.narrow(2, 0, expandedHiddenSize);
        Tensor tildeX = projOut.narrow(2, expandedHiddenSize, expandedHiddenSize);

        Tensor hSeq;
        if (seqLen == 1) {
            // O(1) direct recurrence fast path: bypasses cumsum/logcumsumexp
            Tensor z = k.sigmoid();
            Tensor hTilde = g(tildeX);
            if (h0 == null) {
                hSeq = z.mul(hTilde);
            } else {
                Tensor h0Aligned = (h0.dtype() == k.dtype()) ? h0 : h0.to(k.dtype());
                Tensor oneMinusZ = k.neg().sigmoid(); // exact 1 - sigmoid(k)
                hSeq = oneMinusZ.mul(h0Aligned.unsqueeze(1)).add(z.mul(hTilde));
            }
        } else {
            // Exact linear-h0 log-space parallel scan in >= float32 precision
            ScalarType origDtype = k.dtype();
            ScalarType scanDtype = (origDtype == ScalarType.Double) ? ScalarType.Double : ScalarType.Float;
            Tensor kScan = (origDtype == scanDtype) ? k : k.to(scanDtype);
            Tensor txScan = (origDtype == scanDtype) ? tildeX : tildeX.to(scanDtype);

            Tensor logA = kScan.softplus().neg();               // log(1 - z) = -softplus(k)
            Tensor logZ = kScan.logSigmoid();                   // log(z)     = -softplus(-k)
            Tensor logB = logZ.add(logG(txScan));               // log(z * g(tilde_x))
            Tensor aStar = logA.cumsum(1);                      // A_t = sum_{i<=t} log a_i
            Tensor logH0 = aStar.add(logB.sub(aStar).logcumsumexp(1));
            Tensor hZero = logH0.exp();                         // h_t^(0)

            Tensor hScan;
            if (h0 == null) {
                hScan = hZero;
            } else {
                Tensor h0Scan = (h0.dtype() == scanDtype) ? h0 : h0.to(scanDtype);
                hScan = hZero.add(aStar.exp().mul(h0Scan.unsqueeze(1)));
            }
            hSeq = (origDtype == scanDtype) ? hScan : hScan.to(origDtype);
        }

        Tensor hLast = null;
        if (needState) {
            hLast = (seqLen == 1) ? hSeq.squeeze(1) : hSeq.narrow(1, seqLen - 1, 1).squeeze(1);
        }
        Tensor y = outProj != null ? outProj.forward(hSeq) : hSeq;
        return new Tensor[]{y, hLast};
    }

    /** Positivity-preserving transform g(u) = u + 0.5 (u >= 0) else sigmoid(u). */
    private static Tensor g(Tensor u) {
        return Tensor.where(u.ge(0.0), u.add(0.5), u.sigmoid());
    }

    /**
     * Exact {@code log(g(u)) = log(u + 0.5)} for {@code u >= 0} else {@code log_sigmoid(u)}.
     * Masking negative {@code u} to {@code 0} inside the positive branch guarantees finite
     * values and derivatives in both branches of {@code where} while preserving the exact
     * right-hand derivative {@code d(log g)/du = 2.0} at {@code u == 0}.
     */
    private static Tensor logG(Tensor u) {
        Tensor cond = u.ge(0.0);
        Tensor zero = Tensor.zeros(new Tensor.Options().device(u.device()).dtype(u.dtype()), 1);
        Tensor pos = Tensor.where(cond, u, zero).add(0.5).log();
        Tensor neg = u.logSigmoid();
        return Tensor.where(cond, pos, neg);
    }

    /**
     * Returns the number of expected features in input {@code x}.
     * @return the input feature size.
     */
    public int inputSize() { return inputSize; }

    /**
     * Returns the output hidden size per direction.
     * @return the hidden size.
     */
    public int hiddenSize() { return hiddenSize; }

    /**
     * Returns the internal recurrent state width per layer/direction
     * ({@code floor(expansionFactor * hiddenSize)} when {@code expansionFactor > 1.0},
     * else {@code hiddenSize}).
     * @return the expanded hidden state size.
     */
    public int expandedHiddenSize() { return expandedHiddenSize; }

    /**
     * Returns the number of stacked recurrent layers.
     * @return the number of layers.
     */
    public int numLayers() { return numLayers; }

    /**
     * Returns {@code true} if projections include learnable biases.
     * @return {@code true} if biases are enabled.
     */
    public boolean hasBias() { return bias; }

    /**
     * Returns {@code true} if 3D inputs/outputs use {@code (N, L, H)} layout.
     * @return {@code true} if batch-first.
     */
    public boolean isBatchFirst() { return batchFirst; }

    /**
     * Returns the inter-layer dropout probability.
     * @return the dropout probability.
     */
    public double dropout() { return dropout; }

    /**
     * Returns {@code true} if this MinGRU is bidirectional.
     * @return {@code true} if bidirectional.
     */
    public boolean isBidirectional() { return bidirectional; }

    /**
     * Returns the number of directions ({@code 2} if bidirectional, else {@code 1}).
     * @return {@code 2} if bidirectional, else {@code 1}.
     */
    public int numDirections() { return bidirectional ? 2 : 1; }

    /**
     * Returns the internal hidden-state expansion factor.
     * @return the expansion factor.
     */
    public double expansionFactor() { return expansionFactor; }
}
