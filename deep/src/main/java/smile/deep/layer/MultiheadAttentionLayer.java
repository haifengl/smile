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
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

/**
 * Multi-Head Attention layer with optional Grouped-Query Attention (GQA) and
 * Multi-Query Attention (MQA), backed by native fused
 * {@code at::scaled_dot_product_attention}.
 *
 * <p>Registered submodules follow modern transformer naming:
 * {@code q_proj}, {@code k_proj}, {@code v_proj}, and {@code out_proj}.
 *
 * <p>When {@code needWeights} is {@code false} (the default), execution takes
 * the fused LibTorch SDPA fast path (FlashAttention-2 / cuDNN SDPA / Memory-Efficient
 * Attention on CUDA, optimized kernels on CPU/MPS) with native {@code enable_gqa}
 * support. When {@code needWeights} is {@code true}, explicit softmax attention
 * weights are computed and returned alongside the output.
 *
 * <p>Implements {@link Layer#forward(Tensor)} as self-attention using the
 * configured {@code causal} default so it composes directly inside
 * {@link SequentialBlock}.
 *
 * @author Haifeng Li
 */
public class MultiheadAttentionLayer extends LayerBlock {

    /**
     * Output of a multi-head attention forward pass.
     *
     * @param output  attention output tensor matching the query layout
     *                ({@code (L, E)} unbatched, {@code (L, N, E)} when
     *                {@code batchFirst=false}, or {@code (N, L, E)} when
     *                {@code batchFirst=true}).
     * @param weights attention weights tensor when {@code needWeights=true}
     *                ({@code (N, L, S)} when averaged over heads,
     *                {@code (N, H, L, S)} when unaveraged, or batch-squeezed
     *                for 2D unbatched input), or {@code null} when
     *                {@code needWeights=false}.
     */
    public record Output(Tensor output, Tensor weights) implements AutoCloseable {
        /**
         * Promotes {@code output} (and {@code weights} if non-null) from the
         * current {@link AutoScope} to its parent scope.
         *
         * @return this output record.
         */
        public Output promoteToParent() {
            if (output != null) output.promoteToParent();
            if (weights != null) weights.promoteToParent();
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
                if (weights != null) weights.close();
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
     * Fluent configuration builder for {@link MultiheadAttentionLayer}.
     */
    public static final class Options {
        private final int embedDim;
        private final int numHeads;
        private int numKvHeads;
        private double dropout = 0.0;
        private boolean bias = true;
        private int kdim;
        private int vdim;
        private boolean batchFirst = false;
        private boolean causal = false;
        private Device device;
        private ScalarType dtype;

        /**
         * Constructor.
         *
         * @param embedDim total embedding dimension (must be divisible by {@code numHeads}).
         * @param numHeads number of parallel query attention heads.
         */
        public Options(int embedDim, int numHeads) {
            this.embedDim = embedDim;
            this.numHeads = numHeads;
            this.numKvHeads = numHeads;
            this.kdim = embedDim;
            this.vdim = embedDim;
        }

        /**
         * Sets the number of key/value heads (default: {@code numHeads}).
         * Setting {@code numKvHeads < numHeads} (with {@code numHeads % numKvHeads == 0})
         * enables Grouped-Query Attention (GQA), or Multi-Query Attention (MQA) when {@code 1}.
         *
         * @param numKvHeads number of KV heads.
         * @return this options object.
         */
        public Options numKvHeads(int numKvHeads) {
            this.numKvHeads = numKvHeads;
            return this;
        }

        /**
         * Sets the attention weight dropout probability applied during training (default: 0.0).
         *
         * @param dropout dropout probability in {@code [0.0, 1.0]}.
         * @return this options object.
         */
        public Options dropout(double dropout) {
            this.dropout = dropout;
            return this;
        }

        /**
         * Sets whether input/output projections include learnable bias terms (default: {@code true}).
         *
         * @param bias {@code true} to include bias weights.
         * @return this options object.
         */
        public Options bias(boolean bias) {
            this.bias = bias;
            return this;
        }

        /**
         * Sets the feature dimension of key inputs for cross-attention (default: {@code embedDim}).
         *
         * @param kdim key feature dimension.
         * @return this options object.
         */
        public Options kdim(int kdim) {
            this.kdim = kdim;
            return this;
        }

        /**
         * Sets the feature dimension of value inputs for cross-attention (default: {@code embedDim}).
         *
         * @param vdim value feature dimension.
         * @return this options object.
         */
        public Options vdim(int vdim) {
            this.vdim = vdim;
            return this;
        }

        /**
         * Sets whether 3D inputs/outputs use {@code (N, L, E)} layout instead of
         * {@code (L, N, E)} (default: {@code false}, matching {@code torch.nn.MultiheadAttention}).
         *
         * @param batchFirst {@code true} for batch-first layout.
         * @return this options object.
         */
        public Options batchFirst(boolean batchFirst) {
            this.batchFirst = batchFirst;
            return this;
        }

        /**
         * Sets the default causal masking flag used by {@link #forward(Tensor)} and
         * {@link #forward(Tensor, Tensor, Tensor)} (default: {@code false}).
         *
         * @param causal {@code true} for causal masking by default.
         * @return this options object.
         */
        public Options causal(boolean causal) {
            this.causal = causal;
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
         * Returns the embedding dimension.
         * @return the embedding dimension.
         */
        public int embedDim() { return embedDim; }

        /**
         * Returns the number of query heads.
         * @return the number of query heads.
         */
        public int numHeads() { return numHeads; }

        /**
         * Returns the number of key/value heads.
         * @return the number of key/value heads.
         */
        public int numKvHeads() { return numKvHeads; }

        /**
         * Returns the attention dropout probability.
         * @return the dropout probability.
         */
        public double dropout() { return dropout; }

        /**
         * Returns whether projection biases are enabled.
         * @return {@code true} if biases are enabled.
         */
        public boolean bias() { return bias; }

        /**
         * Returns the key input feature dimension.
         * @return the key feature dimension.
         */
        public int kdim() { return kdim; }

        /**
         * Returns the value input feature dimension.
         * @return the value feature dimension.
         */
        public int vdim() { return vdim; }

        /**
         * Returns whether batch-first layout is enabled.
         * @return {@code true} for {@code (N, L, E)} layout.
         */
        public boolean batchFirst() { return batchFirst; }

        /**
         * Returns whether causal masking is enabled by default.
         * @return {@code true} if causal by default.
         */
        public boolean causal() { return causal; }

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
            if (embedDim <= 0) {
                throw new IllegalArgumentException("embedDim must be positive: " + embedDim);
            }
            if (numHeads <= 0) {
                throw new IllegalArgumentException("numHeads must be positive: " + numHeads);
            }
            if (embedDim % numHeads != 0) {
                throw new IllegalArgumentException(
                        "embedDim (" + embedDim + ") must be divisible by numHeads (" + numHeads + ")");
            }
            if (numKvHeads <= 0 || numKvHeads > numHeads || numHeads % numKvHeads != 0) {
                throw new IllegalArgumentException(
                        "numKvHeads (" + numKvHeads + ") must be in [1, numHeads] and divide numHeads (" + numHeads + ")");
            }
            if (kdim <= 0) {
                throw new IllegalArgumentException("kdim must be positive: " + kdim);
            }
            if (vdim <= 0) {
                throw new IllegalArgumentException("vdim must be positive: " + vdim);
            }
            if (Double.isNaN(dropout) || dropout < 0.0 || dropout > 1.0) {
                throw new IllegalArgumentException("dropout must be in [0, 1], but got " + dropout);
            }
        }
    }

    private final int embedDim;
    private final int numHeads;
    private final int numKvHeads;
    private final int headDim;
    private final int kdim;
    private final int vdim;
    private final double dropout;
    private final boolean bias;
    private final boolean batchFirst;
    private final boolean causal;

    private final LinearLayer qProj;
    private final LinearLayer kProj;
    private final LinearLayer vProj;
    private final LinearLayer outProj;

    /**
     * Creates a new fluent {@link Options} builder.
     *
     * @param embedDim total embedding dimension.
     * @param numHeads number of query attention heads.
     * @return a new {@link Options} instance.
     */
    public static Options options(int embedDim, int numHeads) {
        return new Options(embedDim, numHeads);
    }

    /**
     * Creates a multi-head attention layer with default options
     * ({@code batchFirst=false}, {@code causal=false}, {@code bias=true}, {@code dropout=0.0}).
     *
     * @param embedDim total embedding dimension.
     * @param numHeads number of attention heads.
     */
    public MultiheadAttentionLayer(int embedDim, int numHeads) {
        this(options(embedDim, numHeads));
    }

    /**
     * Creates a multi-head attention layer from the given {@link Options}.
     *
     * @param options the configuration options.
     */
    public MultiheadAttentionLayer(Options options) {
        super("MultiheadAttention");
        Objects.requireNonNull(options, "options");
        options.validate();

        this.embedDim = options.embedDim();
        this.numHeads = options.numHeads();
        this.numKvHeads = options.numKvHeads();
        this.headDim = embedDim / numHeads;
        this.kdim = options.kdim();
        this.vdim = options.vdim();
        this.dropout = options.dropout();
        this.bias = options.bias();
        this.batchFirst = options.batchFirst();
        this.causal = options.causal();

        int kvDim = numKvHeads * headDim;
        this.qProj = new LinearLayer(embedDim, embedDim, bias);
        this.kProj = new LinearLayer(kdim, kvDim, bias);
        this.vProj = new LinearLayer(vdim, kvDim, bias);
        this.outProj = new LinearLayer(embedDim, embedDim, bias);

        add("q_proj", qProj);
        add("k_proj", kProj);
        add("v_proj", vProj);
        add("out_proj", outProj);

        if (options.dtype() != null) {
            Device dev = options.device() != null ? options.device() : Device.CPU();
            to(dev, options.dtype());
        } else if (options.device() != null) {
            to(options.device());
        }
    }

    @Override
    public MultiheadAttentionLayer to(Device device) {
        Objects.requireNonNull(device, "device");
        super.to(device);
        return this;
    }

    @Override
    public MultiheadAttentionLayer to(Device device, ScalarType dtype) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(dtype, "dtype");
        super.to(device, dtype);
        return this;
    }

    /**
     * Self-attention using the configured {@code causal} default; works directly
     * inside {@link SequentialBlock}.
     *
     * @param input 2D {@code (L, E)} or 3D ({@code (L, N, E)} / {@code (N, L, E)}) input tensor.
     * @return the attention output tensor with the same shape as {@code input}.
     */
    @Override
    public Tensor forward(Tensor input) {
        Objects.requireNonNull(input, "input");
        Output out = forward(input, input, input, null, null, causal, false, true);
        return out.output();
    }

    /**
     * Computes attention using the configured {@code causal} default and
     * {@code needWeights = false}.
     *
     * @param query query tensor.
     * @param key   key tensor.
     * @param value value tensor.
     * @return an {@link AutoCloseable} {@link Output} with {@code weights == null}.
     */
    public Output forward(Tensor query, Tensor key, Tensor value) {
        return forward(query, key, value, null, null, causal, false, true);
    }

    /**
     * Computes multi-head (or grouped-query) attention with optional explicit masks,
     * causal masking, and optional attention weight return.
     *
     * <p>Mask conventions match {@code torch.nn.MultiheadAttention}:
     * <ul>
     *   <li>{@code attnMask}: 2D {@code (L, S)}, 3D {@code (N*H, L, S)} or {@code (1, L, S)},
     *       or 4D broadcastable to {@code (N, H, L, S)}. If boolean, {@code true} positions
     *       are masked out ({@code -inf}); if floating-point, values are added to logits.</li>
     *   <li>{@code keyPaddingMask}: {@code (N, S)} (or {@code (S)} for 2D unbatched input).
     *       If boolean, {@code true} positions are ignored ({@code -inf}); if floating-point,
     *       values are added to logits.</li>
     * </ul>
     *
     * @param query              query tensor ({@code (L, E)}, {@code (L, N, E)}, or {@code (N, L, E)}).
     * @param key                key tensor ({@code (S, kdim)}, {@code (S, N, kdim)}, or {@code (N, S, kdim)}).
     * @param value              value tensor ({@code (S, vdim)}, {@code (S, N, vdim)}, or {@code (N, S, vdim)}).
     * @param attnMask           optional attention mask (may be {@code null}).
     * @param keyPaddingMask     optional key padding mask (may be {@code null}).
     * @param isCausal           if {@code true}, applies causal masking.
     * @param needWeights        if {@code true}, computes and returns attention weights.
     * @param averageAttnWeights if {@code true} and {@code needWeights} is {@code true},
     *                           averages attention weights across heads.
     * @return an {@link AutoCloseable} {@link Output} containing {@code output} and optional {@code weights}.
     */
    public Output forward(Tensor query, Tensor key, Tensor value,
                          Tensor attnMask, Tensor keyPaddingMask,
                          boolean isCausal, boolean needWeights, boolean averageAttnWeights) {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");

        int qDim = query.dim();
        if (qDim != 2 && qDim != 3) {
            throw new IllegalArgumentException(
                    "MultiheadAttentionLayer expects 2D or 3D inputs, got query " + qDim + "D");
        }
        if (key.dim() != qDim || value.dim() != qDim) {
            throw new IllegalArgumentException(
                    "query, key, and value must have the same rank, got "
                            + qDim + "D, " + key.dim() + "D, " + value.dim() + "D");
        }
        boolean isBatched = (qDim == 3);

        AutoScope scope = new AutoScope();
        Tensor.push(scope);
        try {
            Tensor qIn = toBatchFirst3D(query, isBatched);
            Tensor kIn = toBatchFirst3D(key, isBatched);
            Tensor vIn = toBatchFirst3D(value, isBatched);

            long batch = qIn.size(0);
            long tgtLen = qIn.size(1);
            long srcLen = kIn.size(1);
            validateShapes(qIn, kIn, vIn, batch, srcLen);

            Tensor q = qProj.forward(qIn)
                    .reshape(batch, tgtLen, numHeads, headDim)
                    .transpose(1, 2); // [N, Hq, L, D]
            Tensor k = kProj.forward(kIn)
                    .reshape(batch, srcLen, numKvHeads, headDim)
                    .transpose(1, 2); // [N, Hkv, S, D]
            Tensor v = vProj.forward(vIn)
                    .reshape(batch, srcLen, numKvHeads, headDim)
                    .transpose(1, 2); // [N, Hkv, S, D]

            double effectiveDropout = isTraining() ? dropout : 0.0;
            boolean useFusedCausal = isCausal && attnMask == null && keyPaddingMask == null && !needWeights;
            Tensor combinedMask = useFusedCausal
                    ? null
                    : buildCombinedMask(attnMask, keyPaddingMask, isCausal, isBatched,
                            batch, tgtLen, srcLen, q.device(), q.dtype());

            Tensor attnOut;
            Tensor attnWeights = null;
            if (!needWeights) {
                boolean enableGqa = numKvHeads != numHeads;
                attnOut = Tensor.scaledDotProductAttention(
                        q, k, v, combinedMask, effectiveDropout, useFusedCausal, null, enableGqa);
            } else {
                Tensor kFull = expandKvHeads(k, batch, srcLen);
                Tensor vFull = expandKvHeads(v, batch, srcLen);
                double scale = 1.0 / Math.sqrt(headDim);
                Tensor scores = q.matmul(kFull.transpose(-2, -1)).mul(scale);
                if (combinedMask != null) {
                    scores = scores.add(combinedMask);
                }
                Tensor probs = scores.softmax(-1);
                Tensor droppedProbs = effectiveDropout > 0.0 ? probs.dropout(effectiveDropout, true) : probs;
                attnOut = droppedProbs.matmul(vFull);

                Tensor weights = averageAttnWeights ? droppedProbs.mean(1, false) : droppedProbs;
                attnWeights = isBatched ? weights : weights.squeeze(0);
            }

            Tensor merged = attnOut.transpose(1, 2).contiguous().reshape(batch, tgtLen, embedDim);
            Tensor projected = outProj.forward(merged);
            Tensor finalOut = fromBatchFirst3D(projected, isBatched);

            finalOut.promoteToParent();
            if (attnWeights != null) {
                attnWeights.promoteToParent();
            }
            return new Output(finalOut, attnWeights);
        } finally {
            Tensor.pop();
        }
    }

    private Tensor toBatchFirst3D(Tensor t, boolean isBatched) {
        if (!isBatched) {
            return t.unsqueeze(0);
        }
        return batchFirst ? t : t.transpose(0, 1);
    }

    private Tensor fromBatchFirst3D(Tensor t, boolean isBatched) {
        if (!isBatched) {
            return t.squeeze(0);
        }
        return batchFirst ? t : t.transpose(0, 1).contiguous();
    }

    private void validateShapes(Tensor qIn, Tensor kIn, Tensor vIn, long batch, long srcLen) {
        if (qIn.size(2) != embedDim) {
            throw new IllegalArgumentException(
                    "query feature dim must equal embedDim (" + embedDim + "), got " + qIn.size(2));
        }
        if (kIn.size(2) != kdim) {
            throw new IllegalArgumentException(
                    "key feature dim must equal kdim (" + kdim + "), got " + kIn.size(2));
        }
        if (vIn.size(2) != vdim) {
            throw new IllegalArgumentException(
                    "value feature dim must equal vdim (" + vdim + "), got " + vIn.size(2));
        }
        if (kIn.size(0) != batch || vIn.size(0) != batch) {
            throw new IllegalArgumentException(
                    "query, key, and value batch sizes must match, got "
                            + batch + ", " + kIn.size(0) + ", " + vIn.size(0));
        }
        if (vIn.size(1) != srcLen) {
            throw new IllegalArgumentException(
                    "key and value sequence lengths must match, got " + srcLen + " and " + vIn.size(1));
        }
    }

    private Tensor expandKvHeads(Tensor kv, long batch, long srcLen) {
        if (numKvHeads == numHeads) {
            return kv;
        }
        int repeats = numHeads / numKvHeads;
        return kv.unsqueeze(2)
                .expand(batch, numKvHeads, repeats, srcLen, headDim)
                .reshape(batch, numHeads, srcLen, headDim);
    }

    private Tensor buildCombinedMask(Tensor attnMask, Tensor keyPaddingMask,
                                     boolean isCausal, boolean isBatched,
                                     long batch, long tgtLen, long srcLen,
                                     Device dev, ScalarType dtype) {
        Tensor combined = null;

        if (attnMask != null) {
            Tensor m = normalizeAttnMask(attnMask, batch, tgtLen, srcLen, dev, dtype);
            combined = m;
        }

        if (keyPaddingMask != null) {
            Tensor kpm = normalizeKeyPaddingMask(keyPaddingMask, isBatched, batch, srcLen, dev, dtype);
            combined = combined == null ? kpm : combined.add(kpm);
        }

        if (isCausal) {
            Tensor causalMask = createCausalMask(tgtLen, srcLen, dev, dtype);
            combined = combined == null ? causalMask : combined.add(causalMask);
        }

        return combined;
    }

    private Tensor normalizeAttnMask(Tensor attnMask, long batch, long tgtLen, long srcLen,
                                     Device dev, ScalarType dtype) {
        Tensor m = toAdditiveMask(attnMask, dev, dtype);
        int ndim = m.dim();
        if (ndim == 2) {
            if (m.size(0) != tgtLen || m.size(1) != srcLen) {
                throw new IllegalArgumentException(
                        "2D attnMask must have shape (" + tgtLen + ", " + srcLen + "), got ("
                                + m.size(0) + ", " + m.size(1) + ")");
            }
            return m.reshape(1, 1, tgtLen, srcLen);
        } else if (ndim == 3) {
            if (m.size(1) != tgtLen || m.size(2) != srcLen) {
                throw new IllegalArgumentException(
                        "3D attnMask trailing shape must be (" + tgtLen + ", " + srcLen + ")");
            }
            long d0 = m.size(0);
            if (d0 == batch * numHeads) {
                return m.reshape(batch, numHeads, tgtLen, srcLen);
            } else if (d0 == 1) {
                return m.reshape(1, 1, tgtLen, srcLen);
            } else {
                throw new IllegalArgumentException(
                        "3D attnMask dim 0 must be batch*numHeads (" + (batch * numHeads)
                                + ") or 1, got " + d0);
            }
        } else if (ndim == 4) {
            long d0 = m.size(0);
            long d1 = m.size(1);
            if ((d0 != 1 && d0 != batch) || (d1 != 1 && d1 != numHeads)) {
                throw new IllegalArgumentException(
                        "4D attnMask leading shape must be (1|batch=" + batch
                                + ", 1|numHeads=" + numHeads + "), got (" + d0 + ", " + d1 + ")");
            }
            if (m.size(2) != tgtLen || m.size(3) != srcLen) {
                throw new IllegalArgumentException(
                        "4D attnMask trailing shape must be (" + tgtLen + ", " + srcLen + "), got ("
                                + m.size(2) + ", " + m.size(3) + ")");
            }
            return m;
        } else {
            throw new IllegalArgumentException(
                    "attnMask must be 2D, 3D, or 4D, got " + ndim + "D");
        }
    }

    private Tensor normalizeKeyPaddingMask(Tensor keyPaddingMask, boolean isBatched,
                                           long batch, long srcLen, Device dev, ScalarType dtype) {
        Tensor m = toAdditiveMask(keyPaddingMask, dev, dtype);
        if (!isBatched && m.dim() == 1) {
            if (m.size(0) != srcLen) {
                throw new IllegalArgumentException(
                        "1D keyPaddingMask must have length " + srcLen + ", got " + m.size(0));
            }
            return m.reshape(1, 1, 1, srcLen);
        }
        if (m.dim() != 2 || m.size(0) != batch || m.size(1) != srcLen) {
            throw new IllegalArgumentException(
                    "keyPaddingMask must have shape (" + batch + ", " + srcLen + ")");
        }
        return m.reshape(batch, 1, 1, srcLen);
    }

    private static Tensor toAdditiveMask(Tensor mask, Device dev, ScalarType dtype) {
        ScalarType md = mask.dtype();
        if (md == ScalarType.Bool) {
            Tensor.Options opts = new Tensor.Options().device(dev).dtype(dtype);
            Tensor negInf = Tensor.empty(opts, 1).fill_(Double.NEGATIVE_INFINITY);
            Tensor zero = Tensor.zeros(opts, 1);
            Tensor cond = mask.device().equals(dev) ? mask : mask.to(dev);
            return Tensor.where(cond, negInf, zero);
        }
        if (md != ScalarType.Float && md != ScalarType.Double
                && md != ScalarType.Half && md != ScalarType.BFloat16) {
            throw new IllegalArgumentException(
                    "attention mask must have Bool or floating-point dtype, got " + md);
        }
        if (!mask.device().equals(dev) || md != dtype) {
            return mask.to(dev, dtype);
        }
        return mask;
    }

    private static Tensor createCausalMask(long tgtLen, long srcLen, Device dev, ScalarType dtype) {
        Tensor ones = Tensor.ones(new Tensor.Options().device(dev).dtype(ScalarType.Bool), tgtLen, srcLen);
        Tensor upper = ones.triu(1);
        Tensor.Options opts = new Tensor.Options().device(dev).dtype(dtype);
        Tensor negInf = Tensor.empty(opts, 1).fill_(Double.NEGATIVE_INFINITY);
        Tensor zero = Tensor.zeros(opts, 1);
        return Tensor.where(upper, negInf, zero).reshape(1, 1, tgtLen, srcLen);
    }

    /**
     * Returns the total embedding dimension.
     * @return the embedding dimension.
     */
    public int embedDim() { return embedDim; }

    /**
     * Returns the number of query attention heads.
     * @return the number of query heads.
     */
    public int numHeads() { return numHeads; }

    /**
     * Returns the number of key/value attention heads.
     * @return the number of KV heads.
     */
    public int numKvHeads() { return numKvHeads; }

    /**
     * Returns the per-head dimension ({@code embedDim / numHeads}).
     * @return the per-head dimension.
     */
    public int headDim() { return headDim; }

    /**
     * Returns the key input feature dimension.
     * @return the key feature dimension.
     */
    public int kdim() { return kdim; }

    /**
     * Returns the value input feature dimension.
     * @return the value feature dimension.
     */
    public int vdim() { return vdim; }

    /**
     * Returns the attention dropout probability.
     * @return the dropout probability.
     */
    public double dropout() { return dropout; }

    /**
     * Returns {@code true} if projections include bias terms.
     * @return {@code true} if bias is enabled.
     */
    public boolean hasBias() { return bias; }

    /**
     * Returns {@code true} if 3D inputs/outputs use {@code (N, L, E)} layout.
     * @return {@code true} if batch-first.
     */
    public boolean isBatchFirst() { return batchFirst; }

    /**
     * Returns {@code true} if causal masking is enabled by default.
     * @return {@code true} if causal by default.
     */
    public boolean isCausal() { return causal; }

    /**
     * Returns the query projection submodule ({@code q_proj}).
     * @return the query projection layer.
     */
    public LinearLayer qProj() { return qProj; }

    /**
     * Returns the key projection submodule ({@code k_proj}).
     * @return the key projection layer.
     */
    public LinearLayer kProj() { return kProj; }

    /**
     * Returns the value projection submodule ({@code v_proj}).
     * @return the value projection layer.
     */
    public LinearLayer vProj() { return vProj; }

    /**
     * Returns the output projection submodule ({@code out_proj}).
     * @return the output projection layer.
     */
    public LinearLayer outProj() { return outProj; }
}
