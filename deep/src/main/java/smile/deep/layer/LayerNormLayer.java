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
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;

import static smile.torch.smile_torch_h.smile_module_free;

/**
 * Layer Normalization over the trailing dimensions matching
 * {@code normalizedShape}, mirroring PyTorch's {@code torch.nn.LayerNorm}:
 * <pre>{@code
 * y = (x - E[x]) / sqrt(Var[x] + eps) * weight + bias
 * }</pre>
 * where {@code Var[x]} is the biased variance over the normalized dimensions.
 * Backed by native fused LibTorch {@code torch::nn::LayerNorm}.
 *
 * @author Haifeng Li
 */
public class LayerNormLayer extends ModuleLayer {
    private final long[] normalizedShape;
    private final double eps;
    private final boolean elementwiseAffine;

    /**
     * Creates a {@link LayerNormLayer} over the last dimension with
     * {@code eps = 1e-5} and {@code elementwiseAffine = true}.
     *
     * @param normalizedDim the size of the trailing feature dimension.
     */
    public LayerNormLayer(int normalizedDim) {
        this(normalizedDim, 1e-5, true);
    }

    /**
     * Creates a {@link LayerNormLayer} over the last dimension with
     * {@code elementwiseAffine = true}.
     *
     * @param normalizedDim the size of the trailing feature dimension.
     * @param eps           value added to the denominator for numerical stability.
     */
    public LayerNormLayer(int normalizedDim, double eps) {
        this(normalizedDim, eps, true);
    }

    /**
     * Creates a {@link LayerNormLayer} over the last dimension.
     *
     * @param normalizedDim     the size of the trailing feature dimension.
     * @param eps               value added to the denominator for numerical stability.
     * @param elementwiseAffine if {@code true}, creates learnable {@code weight} and {@code bias}.
     */
    public LayerNormLayer(int normalizedDim, double eps, boolean elementwiseAffine) {
        this(new long[]{normalizedDim}, eps, elementwiseAffine);
    }

    /**
     * Creates a {@link LayerNormLayer} over the trailing dimensions matching
     * {@code normalizedShape}.
     *
     * @param normalizedShape   expected trailing input dimensions (non-empty, all positive).
     * @param eps               value added to the denominator for numerical stability ({@code >= 0}).
     * @param elementwiseAffine if {@code true}, creates learnable per-element {@code weight} and {@code bias}.
     */
    public LayerNormLayer(long[] normalizedShape, double eps, boolean elementwiseAffine) {
        super(create(normalizedShape, eps, elementwiseAffine));
        this.normalizedShape = normalizedShape.clone();
        this.eps = eps;
        this.elementwiseAffine = elementwiseAffine;
    }

    private static Handles create(long[] normalizedShape, double eps, boolean elementwiseAffine) {
        Objects.requireNonNull(normalizedShape, "normalizedShape");
        if (normalizedShape.length == 0) {
            throw new IllegalArgumentException("normalizedShape must be non-empty");
        }
        for (long d : normalizedShape) {
            if (d <= 0) {
                throw new IllegalArgumentException("normalizedShape entries must be positive, got " + d);
            }
        }
        if (Double.isNaN(eps) || Double.isInfinite(eps) || eps < 0.0) {
            throw new IllegalArgumentException("eps must be finite and non-negative, got " + eps);
        }
        MemorySegment h = Native.layerNormCreate(normalizedShape, eps, elementwiseAffine);
        MemorySegment m;
        try {
            m = Native.layerNormAsModule(h);
        } catch (RuntimeException | Error e) {
            Native.layerNormFree(h);
            throw e;
        }
        return new Handles(h, m, () -> {
            smile_module_free(m);
            Native.layerNormFree(h);
        });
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
    public LayerNormLayer to(Device device) {
        ensureOpen();
        super.to(device);
        return this;
    }

    @Override
    public LayerNormLayer to(Device device, ScalarType dtype) {
        ensureOpen();
        super.to(device, dtype);
        return this;
    }

    /**
     * Applies layer normalization across the trailing dimensions matching
     * {@link #normalizedShape()}.
     *
     * @param input input tensor of shape {@code (*, normalizedShape...)}.
     * @return the normalized output tensor with the same shape as {@code input}.
     */
    @Override
    public Tensor forward(Tensor input) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        return new Tensor(Native.layerNormForward(handle, input.handle()));
    }

    /** Loads parameters from a state dictionary ({@code "weight"}, {@code "bias"}).
     *  @param stateDict map from parameter name to tensor.
     *  @param strict    when {@code true}, requires exact key match. */
    public void loadStateDict(Map<String, Tensor> stateDict, boolean strict) {
        ensureOpen();
        Objects.requireNonNull(stateDict, "stateDict");
        Native.loadStateDict(module, stateDict, strict);
    }

    /** Returns an alias to the named parameter tensor, or {@code null} if absent.
     *  @param name parameter name ({@code "weight"} or {@code "bias"}).
     *  @return the parameter tensor alias, or {@code null}. */
    public Tensor parameter(String name) {
        ensureOpen();
        return Native.moduleParameter(module, name);
    }

    /**
     * Returns a copy of the normalized trailing dimensions.
     * @return the normalized shape.
     */
    public long[] normalizedShape() {
        return normalizedShape.clone();
    }

    /**
     * Returns the numerical stability epsilon.
     * @return epsilon.
     */
    public double eps() {
        return eps;
    }

    /** Returns {@code true} if learnable affine parameters are enabled.
     *  @return {@code true} if {@code weight} and {@code bias} are present. */
    public boolean isElementwiseAffine() {
        return elementwiseAffine;
    }

    /** Returns the learnable scale parameter {@code weight}, or {@code null} if {@code !isElementwiseAffine()}.
     *  @return the weight tensor alias, or {@code null}. */
    public Tensor weight() {
        ensureOpen();
        return elementwiseAffine ? parameter("weight") : null;
    }

    /** Returns the learnable shift parameter {@code bias}, or {@code null} if {@code !isElementwiseAffine()}.
     *  @return the bias tensor alias, or {@code null}. */
    public Tensor bias() {
        ensureOpen();
        return elementwiseAffine ? parameter("bias") : null;
    }
}
