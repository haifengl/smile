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

import static smile.torch.smile_torch_h.*;

/**
 * A 1D convolutional layer over input signals of shape {@code (N, C_in, L)}
 * or unbatched {@code (C_in, L)}, mirroring PyTorch's {@code torch.nn.Conv1d},
 * with first-class causal padding ({@link #causal(int, int, int, int, int, boolean)})
 * and stateless {@code O(1)} streaming inference ({@link #step(Tensor, Tensor)}).
 *
 * @author Haifeng Li
 */
public class Conv1dLayer extends ModuleLayer {
    /**
     * Output of a single streaming causal convolution step.
     *
     * @param output    output tensor of shape {@code (N, C_out, 1)}.
     * @param nextState updated causal convolution window of shape {@code (N, C_in, kernel - 1)}.
     */
    public record StepOutput(Tensor output, Tensor nextState) implements AutoCloseable {
        /**
         * Promotes both tensors from the current {@link smile.util.AutoScope}
         * to its parent scope.
         *
         * @return this step output record.
         */
        public StepOutput promoteToParent() {
            if (output != null) output.promoteToParent();
            if (nextState != null) nextState.promoteToParent();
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
                if (nextState != null) nextState.close();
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

    private final int inChannels;
    private final int outChannels;
    private final int kernelSize;
    private final int stride;
    private final int padding;
    private final int dilation;
    private final int groups;
    private final boolean bias;
    private final boolean causal;
    private final long explicitPadLeft;
    private final long explicitPadRight;

    /**
     * Constructor with default stride 1, padding 0, dilation 1, groups 1,
     * bias enabled, and {@code "zeros"} padding mode.
     *
     * @param in     the number of input channels.
     * @param out    the number of output channels.
     * @param kernel the kernel window size.
     */
    public Conv1dLayer(int in, int out, int kernel) {
        this(in, out, kernel, 1, 0, 1, 1, true, "zeros");
    }

    /**
     * Constructor with explicit integer padding.
     *
     * @param in          the number of input channels.
     * @param out         the number of output channels.
     * @param kernel      the kernel window size.
     * @param stride      the convolution stride.
     * @param padding     symmetric padding added to both sides of the sequence.
     * @param dilation    spacing between kernel elements.
     * @param groups      blocked channel groups ({@code in} and {@code out} must be divisible by {@code groups}).
     * @param bias        if {@code true}, adds a learnable bias.
     * @param paddingMode {@code "zeros"}, {@code "reflect"}, {@code "replicate"}, or {@code "circular"}.
     */
    public Conv1dLayer(int in, int out, int kernel, int stride, int padding,
                       int dilation, int groups, boolean bias, String paddingMode) {
        this(in, out, kernel, stride, padding, dilation, groups, bias, paddingMode, false, 0L, 0L);
    }

    /**
     * Constructor with symbolic {@code "valid"} or {@code "same"} padding.
     * For {@code "same"} padding, {@code stride} must be {@code 1} (matching PyTorch).
     *
     * @param in          the number of input channels.
     * @param out         the number of output channels.
     * @param kernel      the kernel window size.
     * @param stride      the convolution stride (must be {@code 1} when {@code padding="same"}).
     * @param padding     {@code "valid"} or {@code "same"}.
     * @param dilation    spacing between kernel elements.
     * @param groups      blocked channel groups.
     * @param bias        if {@code true}, adds a learnable bias.
     * @param paddingMode {@code "zeros"}, {@code "reflect"}, {@code "replicate"}, or {@code "circular"}.
     */
    public Conv1dLayer(int in, int out, int kernel, int stride, String padding,
                       int dilation, int groups, boolean bias, String paddingMode) {
        this(in, out, kernel, stride,
                nativePaddingForSymbolic(padding, stride, kernel, dilation, paddingMode),
                dilation, groups, bias, paddingMode, false,
                explicitLeftPadForSymbolic(padding, kernel, dilation),
                explicitRightPadForSymbolic(padding, kernel, dilation));
    }

    private Conv1dLayer(int in, int out, int kernel, int stride, int nativePadding,
                        int dilation, int groups, boolean bias, String paddingMode,
                        boolean causal, long explicitPadLeft, long explicitPadRight) {
        super(create(in, out, kernel, stride, nativePadding, dilation, groups, bias, paddingMode));
        this.inChannels = in;
        this.outChannels = out;
        this.kernelSize = kernel;
        this.stride = stride;
        this.padding = nativePadding;
        this.dilation = dilation;
        this.groups = groups;
        this.bias = bias;
        this.causal = causal;
        this.explicitPadLeft = explicitPadLeft;
        this.explicitPadRight = explicitPadRight;
    }

    /**
     * Creates a strictly causal 1D convolution layer ({@code stride = 1}) that
     * left-pads inputs by {@code (kernel - 1) * dilation} zeros before applying
     * the convolution, guaranteeing {@code y_t} depends only on {@code x_{<= t}}
     * and preserving sequence length {@code L_out == L_in}.
     *
     * @param in       the number of input channels.
     * @param out      the number of output channels.
     * @param kernel   the kernel window size.
     * @param dilation spacing between kernel elements.
     * @param groups   blocked channel groups (pass {@code in == out == groups} for depthwise).
     * @param bias     if {@code true}, adds a learnable bias.
     * @return a strictly causal {@link Conv1dLayer}.
     */
    public static Conv1dLayer causal(int in, int out, int kernel, int dilation, int groups, boolean bias) {
        if (kernel <= 0) {
            throw new IllegalArgumentException("kernel must be positive: " + kernel);
        }
        if (dilation <= 0) {
            throw new IllegalArgumentException("dilation must be positive: " + dilation);
        }
        long leftPad = (long) (kernel - 1) * dilation;
        return new Conv1dLayer(in, out, kernel, 1, 0, dilation, groups, bias, "zeros", true, leftPad, 0L);
    }

    private static int nativePaddingForSymbolic(String padding, int stride, int kernel,
                                                int dilation, String paddingMode) {
        Objects.requireNonNull(padding, "padding");
        Objects.requireNonNull(paddingMode, "paddingMode");
        if (kernel <= 0 || dilation <= 0) {
            throw new IllegalArgumentException("kernel and dilation must be positive");
        }
        return switch (padding) {
            case "valid" -> 0;
            case "same" -> {
                if (stride != 1) {
                    throw new IllegalArgumentException(
                            "padding='same' is not supported for strided convolutions (stride=" + stride + ")");
                }
                long total = (long) dilation * (kernel - 1);
                if ((total % 2) == 0) {
                    yield Math.toIntExact(total / 2);
                }
                if (!"zeros".equals(paddingMode)) {
                    throw new IllegalArgumentException(
                            "asymmetric padding='same' (even kernel with odd dilation) only supports paddingMode='zeros', got "
                                    + paddingMode);
                }
                yield 0;
            }
            default -> throw new IllegalArgumentException(
                    "padding has to be either 'valid' or 'same', but got " + padding);
        };
    }

    private static long explicitLeftPadForSymbolic(String padding, int kernel, int dilation) {
        if (!"same".equals(padding)) {
            return 0L;
        }
        long total = (long) dilation * (kernel - 1);
        return (total % 2) == 0 ? 0L : total / 2;
    }

    private static long explicitRightPadForSymbolic(String padding, int kernel, int dilation) {
        if (!"same".equals(padding)) {
            return 0L;
        }
        long total = (long) dilation * (kernel - 1);
        return (total % 2) == 0 ? 0L : total - (total / 2);
    }

    private static int paddingMode(String paddingMode) {
        Objects.requireNonNull(paddingMode, "paddingMode");
        return switch (paddingMode) {
            case "zeros" -> ST_PAD_ZEROS();
            case "reflect" -> ST_PAD_REFLECT();
            case "replicate" -> ST_PAD_REPLICATE();
            case "circular" -> ST_PAD_CIRCULAR();
            default -> throw new IllegalArgumentException(
                    "paddingMode has to be 'zeros', 'reflect', 'replicate' or 'circular', but got " + paddingMode);
        };
    }

    private static Handles create(int in, int out, int kernel, int stride, int padding,
                                  int dilation, int groups, boolean bias, String paddingMode) {
        if (in <= 0) throw new IllegalArgumentException("in channels must be positive: " + in);
        if (out <= 0) throw new IllegalArgumentException("out channels must be positive: " + out);
        if (kernel <= 0) throw new IllegalArgumentException("kernel must be positive: " + kernel);
        if (stride <= 0) throw new IllegalArgumentException("stride must be positive: " + stride);
        if (padding < 0) throw new IllegalArgumentException("padding must be non-negative: " + padding);
        if (dilation <= 0) throw new IllegalArgumentException("dilation must be positive: " + dilation);
        if (groups <= 0) throw new IllegalArgumentException("groups must be positive: " + groups);
        if ((in % groups) != 0 || (out % groups) != 0) {
            throw new IllegalArgumentException(
                    "in (" + in + ") and out (" + out + ") channels must be divisible by groups (" + groups + ")");
        }
        int padMode = paddingMode(paddingMode);
        MemorySegment h = Native.conv1dCreate(in, out, kernel, stride, padding, dilation, groups, bias, padMode);
        MemorySegment m;
        try {
            m = Native.conv1dAsModule(h);
        } catch (RuntimeException | Error e) {
            Native.conv1dFree(h);
            throw e;
        }
        return new Handles(h, m, () -> {
            smile_module_free(m);
            Native.conv1dFree(h);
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
    public Conv1dLayer to(Device device) {
        ensureOpen();
        super.to(device);
        return this;
    }

    @Override
    public Conv1dLayer to(Device device, ScalarType dtype) {
        ensureOpen();
        super.to(device, dtype);
        return this;
    }

    /**
     * Applies 1D convolution to an input tensor of shape {@code (N, C_in, L)}
     * or unbatched {@code (C_in, L)}. When {@link #isCausal()} is {@code true},
     * left-pads with {@code (kernel - 1) * dilation} zeros prior to convolution.
     *
     * @param input the input tensor.
     * @return the convolved output tensor.
     */
    @Override
    public Tensor forward(Tensor input) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        if (explicitPadLeft > 0 || explicitPadRight > 0) {
            try (Tensor padded = input.pad(new long[]{explicitPadLeft, explicitPadRight}, 0.0)) {
                return new Tensor(Native.conv1dForward(handle, padded.handle()));
            }
        }
        return new Tensor(Native.conv1dForward(handle, input.handle()));
    }

    /**
     * Runs the native {@code Conv1d} module directly without applying causal or
     * symbolic explicit padding. Used internally by composite sequence layers
     * ({@link GatedDeltaNetLayer}, {@link Mamba2Layer}) that prepend a prior
     * {@code convState} window manually.
     */
    Tensor forwardUnpadded(Tensor input) {
        ensureOpen();
        Objects.requireNonNull(input, "input");
        return new Tensor(Native.conv1dForward(handle, input.handle()));
    }

    /**
     * Streaming {@code O(1)} causal step for a single timestep {@code x} of shape
     * {@code (N, C_in, 1)} and prior convolution window {@code convState} of shape
     * {@code (N, C_in, kernel - 1)} (or {@code null} to initialize with zeros).
     *
     * <p>Never mutates {@code convState}. Valid only when {@link #isCausal()} is
     * {@code true}, {@link #stride()} is {@code 1}, and {@link #dilation()} is {@code 1}.
     *
     * @param x         single-step input tensor of shape {@code (N, C_in, 1)}.
     * @param convState prior causal window of shape {@code (N, C_in, kernel - 1)}, or {@code null}.
     * @return an {@link AutoCloseable} {@link StepOutput} containing {@code (output, nextState)}.
     */
    public StepOutput step(Tensor x, Tensor convState) {
        ensureOpen();
        Objects.requireNonNull(x, "x");
        if (!causal || stride != 1 || dilation != 1) {
            throw new IllegalStateException(
                    "step() is only supported for causal Conv1dLayer with stride=1 and dilation=1");
        }
        if (x.dim() != 3 || x.size(1) != inChannels || x.size(2) != 1) {
            throw new IllegalArgumentException(
                    "step() expects x of shape (N, " + inChannels + ", 1), got "
                            + java.util.Arrays.toString(x.shape()));
        }
        long batch = x.size(0);
        int stateLen = kernelSize - 1;
        if (convState != null) {
            if (convState.dim() != 3
                    || convState.size(0) != batch
                    || convState.size(1) != inChannels
                    || convState.size(2) != stateLen) {
                throw new IllegalArgumentException(
                        "step() expects convState of shape (" + batch + ", " + inChannels + ", " + stateLen
                                + "), got " + java.util.Arrays.toString(convState.shape()));
            }
        }

        if (stateLen == 0) {
            Tensor y = new Tensor(Native.conv1dForward(handle, x.handle()));
            Tensor nextState;
            try (Tensor emptyView = x.narrow(2, 0, 0)) {
                nextState = emptyView.contiguous();
            } catch (RuntimeException | Error e) {
                y.close();
                throw e;
            }
            return new StepOutput(y, nextState);
        }

        Tensor ownedZeroState = null;
        Tensor window = null;
        Tensor y = null;
        Tensor nextState = null;
        try {
            Tensor state = convState;
            if (state == null) {
                ownedZeroState = Tensor.zeros(
                        new Tensor.Options().dtype(x.dtype()).device(x.device()),
                        batch, inChannels, stateLen);
                state = ownedZeroState;
            }
            window = Tensor.cat(2, state, x);
            y = new Tensor(Native.conv1dForward(handle, window.handle()));
            try (Tensor nextView = window.narrow(2, 1, stateLen)) {
                nextState = nextView.contiguous();
            }
            return new StepOutput(y, nextState);
        } catch (RuntimeException | Error e) {
            if (y != null) y.close();
            if (nextState != null) nextState.close();
            throw e;
        } finally {
            if (window != null) window.close();
            if (ownedZeroState != null) ownedZeroState.close();
        }
    }

    /** Loads parameters from a state dictionary ({@code "weight"}, optional {@code "bias"}).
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
     * Returns the number of input channels.
     * @return the number of input channels.
     */
    public int inChannels() { return inChannels; }

    /**
     * Returns the number of output channels.
     * @return the number of output channels.
     */
    public int outChannels() { return outChannels; }

    /**
     * Returns the kernel window size.
     * @return the kernel size.
     */
    public int kernelSize() { return kernelSize; }

    /**
     * Returns the convolution stride.
     * @return the stride.
     */
    public int stride() { return stride; }

    /**
     * Returns the symmetric native padding ({@code 0} for causal mode or
     * asymmetric {@code "same"} padding).
     * @return the padding.
     */
    public int padding() { return padding; }

    /**
     * Returns the kernel dilation.
     * @return the dilation.
     */
    public int dilation() { return dilation; }

    /**
     * Returns the number of channel groups.
     * @return the groups count.
     */
    public int groups() { return groups; }

    /**
     * Returns {@code true} if bias is enabled.
     * @return {@code true} if bias is enabled.
     */
    public boolean hasBias() { return bias; }

    /**
     * Returns {@code true} if this convolution is strictly causal.
     * @return {@code true} if causal.
     */
    public boolean isCausal() { return causal; }

    /** Returns the convolution weight tensor alias of shape {@code (out, in / groups, kernel)}.
     *  @return the weight tensor alias. */
    public Tensor weight() {
        return parameter("weight");
    }

    /** Returns the bias tensor alias of shape {@code (out)}, or {@code null} when {@code !hasBias()}.
     *  @return the bias tensor alias, or {@code null}. */
    public Tensor bias() {
        ensureOpen();
        return bias ? parameter("bias") : null;
    }
}
