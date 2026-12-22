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
import java.util.function.Function;
import smile.deep.activation.*;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Native;
import smile.torch.smile_torch_h;

/**
 * A layer in the neural network.
 *
 * @author Haifeng Li
 */
public interface Layer extends Function<Tensor, Tensor> {
    /**
     * Forward propagation (or forward pass) through the layer.
     *
     * @param input the input tensor.
     * @return the output tensor.
     */
    Tensor forward(Tensor input);

    @Override
    default Tensor apply(Tensor input) {
        return forward(input);
    }

    /**
     * Returns the native {@code ST_Module} handle for this layer.
     * @return the native {@code ST_Module} handle.
     */
    MemorySegment module();

    /**
     * Returns the layer/module name.
     * @return the layer/module name.
     */
    default String name() {
        MemorySegment name = smile_torch_h.smile_module_name(module());
        if (name == null || name.address() == 0) {
            return getClass().getSimpleName();
        }
        return name.reinterpret(Long.MAX_VALUE).getString(0);
    }

    /**
     * Returns the parameters and buffers of this layer by name, recursively, in registration order. The tensors share
     * storage with the layer and do not require grad. This is the content persisted by {@code save} as safetensors.
     *
     * @return the weights.
     */
    default Map<String, Tensor> weights() {
        return smile.torch.NamedTensors.list(module(), true);
    }

    /**
     * Copies tensors into the parameters and buffers of this layer by name. Dtype and device are converted.
     *
     * @param weights the weights by name.
     * @param strict  if true, missing or unexpected keys are an error that names them.
     */
    default void loadWeights(Map<String, Tensor> weights, boolean strict) {
        smile.torch.NamedTensors.load(module(), weights, strict);
    }

    /**
     * Returns true if this layer is in training mode.
     * @return true if this layer is in training mode.
     */
    default boolean isTraining() {
        return smile_torch_h.smile_module_is_training(module()) != 0;
    }

    /**
     * Sets this layer in training mode.
     */
    default void train() {
        smile_torch_h.smile_module_train(module(), 1);
    }

    /**
     * Sets this layer in evaluation/inference mode.
     */
    default void eval() {
        smile_torch_h.smile_module_eval(module());
    }

    /**
     * Moves the layer block to a device.
     * @param device the compute device.
     * @return this layer.
     */
    default Layer to(Device device) {
        Objects.requireNonNull(device, "device");
        MemorySegment m = module();
        MemorySegment d = device.toNative();
        try {
            smile_torch_h.smile_module_to_device(m, d, 1);
        } finally {
            smile_torch_h.smile_device_free(d);
        }
        String err = Native.lastError();
        if (!err.isEmpty()) {
            throw new RuntimeException(err);
        }
        return this;
    }

    /**
     * Moves the layer block to a device.
     * @param device the compute device.
     * @param dtype the data type.
     * @return this layer.
     */
    default Layer to(Device device, ScalarType dtype) {
        Objects.requireNonNull(device, "device");
        Objects.requireNonNull(dtype, "dtype");
        MemorySegment m = module();
        MemorySegment d = device.toNative();
        try {
            smile_torch_h.smile_module_to_dtype(m, d, dtype.code(), 1);
        } finally {
            smile_torch_h.smile_device_free(d);
        }
        String err = Native.lastError();
        if (!err.isEmpty()) {
            throw new RuntimeException(err);
        }
        return this;
    }

    /**
     * Returns a linear fully connected layer.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static LinearLayer linear(int in, int out) {
        return new LinearLayer(in, out);
    }

    /**
     * Returns a fully connected layer with ReLU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock relu(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new ReLU(true)
        );
    }

    /**
     * Returns a fully connected layer with ReLU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @param dropout the optional dropout probability.
     * @return a fully connected layer.
     */
    static SequentialBlock relu(int in, int out, double dropout) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new ReLU(true),
                new DropoutLayer(dropout)
        );
    }

    /**
     * Returns a fully connected layer with leaky ReLU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @param negativeSlope Controls the angle of the negative slope in leaky ReLU,
     *                     which is used for negative input values.
     * @return a fully connected layer.
     */
    static SequentialBlock leaky(int in, int out, double negativeSlope) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new LeakyReLU(negativeSlope, true)
        );
    }

    /**
     * Returns a fully connected layer with leaky ReLU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @param negativeSlope Controls the angle of the negative slope in leaky ReLU,
     *                     which is used for negative input values.
     * @param dropout the optional dropout probability.
     * @return a fully connected layer.
     */
    static SequentialBlock leaky(int in, int out, double negativeSlope, double dropout) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new LeakyReLU(negativeSlope, true),
                new DropoutLayer(dropout)
        );
    }

    /**
     * Returns a fully connected layer with GELU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock gelu(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new GELU(true)
        );
    }

    /**
     * Returns a fully connected layer with GELU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @param dropout the optional dropout probability.
     * @return a fully connected layer.
     */
    static SequentialBlock gelu(int in, int out, double dropout) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new GELU(true),
                new DropoutLayer(dropout)
        );
    }

    /**
     * Returns a fully connected layer with SiLU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock silu(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new SiLU(true)
        );
    }

    /**
     * Returns a fully connected layer with SiLU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @param dropout the optional dropout probability.
     * @return a fully connected layer.
     */
    static SequentialBlock silu(int in, int out, double dropout) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new SiLU(true),
                new DropoutLayer(dropout)
        );
    }

    /**
     * Returns a fully connected layer with tanh activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock tanh(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new Tanh(true)
        );
    }

    /**
     * Returns a fully connected layer with sigmoid activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock sigmoid(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new Sigmoid(true)
        );
    }

    /**
     * Returns a fully connected layer with log sigmoid activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock logSigmoid(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new LogSigmoid()
        );
    }

    /**
     * Returns a fully connected layer with softmax activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock softmax(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new Softmax()
        );
    }

    /**
     * Returns a fully connected layer with log softmax activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock logSoftmax(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new LogSoftmax()
        );
    }

    /**
     * Returns a fully connected layer with tanh shrink activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock tanhShrink(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new TanhShrink()
        );
    }

    /**
     * Returns a fully connected layer with soft shrink activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock softShrink(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new SoftShrink()
        );
    }

    /**
     * Returns a fully connected layer with hard shrink activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock hardShrink(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new HardShrink()
        );
    }

    /**
     * Returns a fully connected layer with ELU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock elu(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new ELU(1.0, true)
        );
    }

    /**
     * Returns a fully connected layer with ELU activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @param alpha the alpha value for the ELU formulation.
     * @return a fully connected layer.
     */
    static SequentialBlock elu(int in, int out, double alpha) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new ELU(alpha, true)
        );
    }

    /**
     * Returns a fully connected layer with Hard Swish activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock hardswish(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new Hardswish(true)
        );
    }

    /**
     * Returns a fully connected layer with Mish activation function.
     * @param in the number of input features.
     * @param out the number of output features.
     * @return a fully connected layer.
     */
    static SequentialBlock mish(int in, int out) {
        return new SequentialBlock(
                new LinearLayer(in, out),
                new Mish(true)
        );
    }

    /**
     * Returns a convolutional layer.
     * @param in the number of input channels.
     * @param out the number of output features.
     * @param kernel the window/kernel size.
     * @return a convolutional layer.
     */
    static Conv2dLayer conv2d(int in, int out, int kernel) {
        return new Conv2dLayer(in, out, kernel, 1, 0, 1, 1, true, "zeros");
    }

    /**
     * Returns a convolutional layer.
     * @param in the number of input channels.
     * @param out the number of output channels/features.
     * @param kernel the window/kernel size.
     * @param stride controls the stride for the cross-correlation.
     * @param padding controls the amount of padding applied on both sides.
     * @param dilation controls the spacing between the kernel points.
     * @param groups controls the connections between inputs and outputs.
     *              The in channels and out channels must both be divisible by groups.
     * @param bias If true, adds a learnable bias to the output.
     * @param paddingMode "zeros", "reflect", "replicate" or "circular".
     * @return a convolutional layer.
     */
    static Conv2dLayer conv2d(int in, int out, int kernel, int stride, int padding, int dilation, int groups, boolean bias, String paddingMode) {
        return new Conv2dLayer(in, out, kernel, stride, padding, dilation, groups, bias, paddingMode);
    }

    /**
     * Returns a convolutional layer.
     * @param in the number of input channels.
     * @param out the number of output channels/features.
     * @param size the window/kernel size.
     * @param stride controls the stride for the cross-correlation.
     * @param padding "valid" or "same". With "valid" padding, there's no
     *               "made-up" padding inputs. It drops the right-most columns
     *               (or bottom-most rows). "same" tries to pad evenly left
     *               and right, but if the amount of columns to be added
     *               is odd, it will add the extra column to the right.
     *               If stride is 1, the layer's outputs will have the
     *               same spatial dimensions as its inputs.
     * @param dilation controls the spacing between the kernel points.
     * @param groups controls the connections between inputs and outputs.
     *              The in channels and out channels must both be divisible by groups.
     * @param bias If true, adds a learnable bias to the output.
     * @param paddingMode "zeros", "reflect", "replicate" or "circular".
     * @return a convolutional layer.
     */
    static Conv2dLayer conv2d(int in, int out, int size, int stride, String padding, int dilation, int groups, boolean bias, String paddingMode) {
        return new Conv2dLayer(in, out, size, stride, padding, dilation, groups, bias, paddingMode);
    }

    /**
     * Returns a max pooling layer that reduces a tensor by combining cells,
     * and assigning the maximum value of the input cells to the output cell.
     * @param size the window/kernel size.
     * @return a max pooling layer.
     */
    static MaxPool2dLayer maxPool2d(int size) {
        return new MaxPool2dLayer(size);
    }

    /**
     * Returns an average pooling layer that reduces a tensor by combining cells,
     * and assigning the average value of the input cells to the output cell.
     * @param size the window/kernel size.
     * @return an average pooling layer.
     */
    static AvgPool2dLayer avgPool2d(int size) {
        return new AvgPool2dLayer(size);
    }

    /**
     * Returns an adaptive average pooling layer.
     * @param size the output size.
     * @return an adaptive average pooling layer.
     */
    static AdaptiveAvgPool2dLayer adaptiveAvgPool2d(int size) {
        return new AdaptiveAvgPool2dLayer(size);
    }

    /**
     * Returns a normalization layer that re-centers and normalizes the output
     * of one layer before feeding it to another. Centering and scaling the
     * intermediate tensors has a number of beneficial effects, such as allowing
     * higher learning rates without exploding/vanishing gradients.
     * @param in the number of input features.
     * @return a normalization layer.
     */
    static BatchNorm1dLayer batchNorm1d(int in) {
        return new BatchNorm1dLayer(in);
    }

    /**
     * Returns a normalization layer that re-centers and normalizes the output
     * of one layer before feeding it to another. Centering and scaling the
     * intermediate tensors has a number of beneficial effects, such as allowing
     * higher learning rates without exploding/vanishing gradients.
     * @param in the number of input features.
     * @param eps a value added to the denominator for numerical stability.
     * @param momentum the value used for the running_mean and running_var
     *                computation. Can be set to 0.0 for cumulative moving average
     *                (i.e. simple average).
     * @param affine when set to true, this layer has learnable affine parameters.
     * @return a normalization layer.
     */
    static BatchNorm1dLayer batchNorm1d(int in, double eps, double momentum, boolean affine) {
        return new BatchNorm1dLayer(in, eps, momentum, affine);
    }

    /**
     * Returns a normalization layer that re-centers and normalizes the output
     * of one layer before feeding it to another. Centering and scaling the
     * intermediate tensors has a number of beneficial effects, such as allowing
     * higher learning rates without exploding/vanishing gradients.
     * @param in the number of input features.
     * @return a normalization layer.
     */
    static BatchNorm2dLayer batchNorm2d(int in) {
        return new BatchNorm2dLayer(in);
    }

    /**
     * Returns a normalization layer that re-centers and normalizes the output
     * of one layer before feeding it to another. Centering and scaling the
     * intermediate tensors has a number of beneficial effects, such as allowing
     * higher learning rates without exploding/vanishing gradients.
     * @param in the number of input features.
     * @param eps a value added to the denominator for numerical stability.
     * @param momentum the value used for the running_mean and running_var
     *                computation. Can be set to 0.0 for cumulative moving average
     *                (i.e. simple average).
     * @param affine when set to true, this layer has learnable affine parameters.
     * @return a normalization layer.
     */
    static BatchNorm2dLayer batchNorm2d(int in, double eps, double momentum, boolean affine) {
        return new BatchNorm2dLayer(in, eps, momentum, affine);
    }

    /**
     * Returns a dropout layer that randomly zeroes some of the elements of
     * the input tensor with probability p during training. The zeroed
     * elements are chosen independently for each forward call and are
     * sampled from a Bernoulli distribution. Each channel will be zeroed
     * out independently on every forward call.
     * <p>
     * This has proven to be an effective technique for regularization
     * and preventing the co-adaptation of neurons as described in the
     * paper "Improving Neural Networks by Preventing Co-adaptation
     * of Feature Detectors".
     *
     * @param p the probability of an element to be zeroed.
     * @return a dropout layer.
     */
    static DropoutLayer dropout(double p) {
        return new DropoutLayer(p);
    }

    /**
     * Returns an embedding layer that is a simple lookup table that stores
     * embeddings of a fixed dictionary and size.
     * <p>
     * This layer is often used to store word embeddings and retrieve them
     * using indices. The input to the module is a list of indices, and the
     * output is the corresponding word embeddings.
     *
     * @param numTokens the size of the dictionary of embeddings.
     * @param dim the size of each embedding vector.
     * @return an embedding layer.
     */
    static EmbeddingLayer embedding(int numTokens, int dim) {
        return embedding(numTokens, dim, 1.0);
    }

    /**
     * Returns an embedding layer that is a simple lookup table that stores
     * embeddings of a fixed dictionary and size.
     * <p>
     * This layer is often used to store word embeddings and retrieve them
     * using indices. The input to the module is a list of indices, and the
     * output is the corresponding word embeddings.
     *
     * @param numTokens the size of the dictionary of embeddings.
     * @param dim the size of each embedding vector.
     * @param alpha optional scaling factor.
     * @return an embedding layer.
     */
    static EmbeddingLayer embedding(int numTokens, int dim, double alpha) {
        return new EmbeddingLayer(numTokens, dim, alpha);
    }

    /**
     * Returns a group normalization layer. The input channels are separated
     * into groups and the mean and standard-deviation are calculated separately
     * over each group.
     * @param groups the number of groups to separate the channels into.
     *               The number of channels must be divisible by groups.
     * @param channels the number of input channels.
     * @return a group normalization layer.
     */
    static GroupNormLayer groupNorm(int groups, int channels) {
        return new GroupNormLayer(groups, channels);
    }

    /**
     * Returns an RMS normalization layer. RMSNorm regularizes the summed
     * inputs according to root mean square (RMS), giving the model
     * re-scaling invariance and implicit learning rate adaptation.
     * @param dim the layer/feature dimension to normalize.
     * @return an RMS normalization layer.
     */
    static RMSNormLayer rmsNorm(int dim) {
        return new RMSNormLayer(dim);
    }

    /**
     * Returns a single-layer unidirectional Gated Recurrent Unit (GRU) layer
     * with bias enabled and {@code (L, N, H_in)} batch layout.
     * @param inputSize the number of expected features in the input.
     * @param hiddenSize the number of features in the hidden state.
     * @return a GRU layer.
     */
    static GRULayer gru(int inputSize, int hiddenSize) {
        return new GRULayer(inputSize, hiddenSize);
    }

    /**
     * Returns a multi-layer unidirectional Gated Recurrent Unit (GRU) layer
     * with bias enabled and {@code (L, N, H_in)} batch layout.
     * @param inputSize the number of expected features in the input.
     * @param hiddenSize the number of features in the hidden state.
     * @param numLayers the number of stacked recurrent layers.
     * @return a GRU layer.
     */
    static GRULayer gru(int inputSize, int hiddenSize, int numLayers) {
        return new GRULayer(inputSize, hiddenSize, numLayers);
    }

    /**
     * Returns a Gated Recurrent Unit (GRU) layer with full configuration.
     * @param inputSize the number of expected features in the input.
     * @param hiddenSize the number of features in the hidden state.
     * @param numLayers the number of stacked recurrent layers.
     * @param bias if {@code false}, the layer does not use bias weights.
     * @param batchFirst if {@code true}, input and output tensors are provided
     *                   as {@code (N, L, H)} instead of {@code (L, N, H)}.
     * @param dropout inter-layer dropout probability in {@code [0, 1]}.
     * @param bidirectional if {@code true}, becomes a bidirectional GRU.
     * @return a GRU layer.
     */
    static GRULayer gru(int inputSize, int hiddenSize, int numLayers,
                        boolean bias, boolean batchFirst,
                        double dropout, boolean bidirectional) {
        return new GRULayer(inputSize, hiddenSize, numLayers, bias, batchFirst, dropout, bidirectional);
    }

    /**
     * Returns a Gated Recurrent Unit (GRU) layer configured by the given options.
     * @param options the GRU configuration options.
     * @return a GRU layer.
     */
    static GRULayer gru(GRULayer.Options options) {
        return new GRULayer(options);
    }

    /**
     * Returns a single-layer unidirectional Long Short-Term Memory (LSTM) layer
     * with bias enabled and {@code (L, N, H_in)} batch layout.
     * @param inputSize  the number of expected features in the input.
     * @param hiddenSize the number of features in the hidden/cell state.
     * @return an LSTM layer.
     */
    static LSTMLayer lstm(int inputSize, int hiddenSize) {
        return new LSTMLayer(inputSize, hiddenSize);
    }

    /**
     * Returns a multi-layer unidirectional Long Short-Term Memory (LSTM) layer
     * with bias enabled and {@code (L, N, H_in)} batch layout.
     * @param inputSize  the number of expected features in the input.
     * @param hiddenSize the number of features in the hidden/cell state.
     * @param numLayers  the number of stacked recurrent layers.
     * @return an LSTM layer.
     */
    static LSTMLayer lstm(int inputSize, int hiddenSize, int numLayers) {
        return new LSTMLayer(inputSize, hiddenSize, numLayers);
    }

    /**
     * Returns an LSTM layer configured by the given options.
     * @param options the LSTM configuration options.
     * @return an LSTM layer.
     */
    static LSTMLayer lstm(LSTMLayer.Options options) {
        return new LSTMLayer(options);
    }

    /**
     * Returns a 1D convolutional layer with default stride 1, padding 0,
     * dilation 1, groups 1, and bias enabled.
     * @param in     the number of input channels.
     * @param out    the number of output channels.
     * @param kernel the kernel window size.
     * @return a 1D convolutional layer.
     */
    static Conv1dLayer conv1d(int in, int out, int kernel) {
        return new Conv1dLayer(in, out, kernel);
    }

    /**
     * Returns a 1D convolutional layer, optionally strictly causal.
     * @param in     the number of input channels.
     * @param out    the number of output channels.
     * @param kernel the kernel window size.
     * @param causal if {@code true}, returns a strictly causal Conv1d.
     * @return a 1D convolutional layer.
     */
    static Conv1dLayer conv1d(int in, int out, int kernel, boolean causal) {
        return causal ? Conv1dLayer.causal(in, out, kernel, 1, 1, true) : new Conv1dLayer(in, out, kernel);
    }

    /**
     * Returns a 1D convolutional layer with full configuration.
     * @param in          the number of input channels.
     * @param out         the number of output channels.
     * @param kernel      the kernel window size.
     * @param stride      the convolution stride.
     * @param padding     symmetric padding added to both sides.
     * @param dilation    spacing between kernel elements.
     * @param groups      blocked channel groups.
     * @param bias        if {@code true}, adds a learnable bias.
     * @param paddingMode {@code "zeros"}, {@code "reflect"}, {@code "replicate"}, or {@code "circular"}.
     * @return a 1D convolutional layer.
     */
    static Conv1dLayer conv1d(int in, int out, int kernel, int stride, int padding,
                              int dilation, int groups, boolean bias, String paddingMode) {
        return new Conv1dLayer(in, out, kernel, stride, padding, dilation, groups, bias, paddingMode);
    }

    /**
     * Returns a strictly causal 1D convolutional layer ({@code stride = 1})
     * suitable for TCNs, Mamba-2, and Gated DeltaNet blocks.
     * @param in       the number of input channels.
     * @param out      the number of output channels.
     * @param kernel   the kernel window size.
     * @param dilation spacing between kernel elements.
     * @param groups   blocked channel groups.
     * @param bias     if {@code true}, adds a learnable bias.
     * @return a strictly causal 1D convolutional layer.
     */
    static Conv1dLayer causalConv1d(int in, int out, int kernel, int dilation, int groups, boolean bias) {
        return Conv1dLayer.causal(in, out, kernel, dilation, groups, bias);
    }

    /**
     * Returns a Layer Normalization layer over the last dimension with
     * {@code eps = 1e-5} and {@code elementwiseAffine = true}.
     * @param normalizedDim the trailing feature dimension to normalize.
     * @return a layer normalization layer.
     */
    static LayerNormLayer layerNorm(int normalizedDim) {
        return new LayerNormLayer(normalizedDim);
    }

    /**
     * Returns a Layer Normalization layer over the last dimension with
     * {@code elementwiseAffine = true}.
     * @param normalizedDim the trailing feature dimension to normalize.
     * @param eps           numerical stability epsilon.
     * @return a layer normalization layer.
     */
    static LayerNormLayer layerNorm(int normalizedDim, double eps) {
        return new LayerNormLayer(normalizedDim, eps);
    }

    /**
     * Returns a Layer Normalization layer over the trailing dimensions matching
     * {@code normalizedShape}.
     * @param normalizedShape   expected trailing input dimensions.
     * @param eps               numerical stability epsilon.
     * @param elementwiseAffine if {@code true}, creates learnable {@code weight} and {@code bias}.
     * @return a layer normalization layer.
     */
    static LayerNormLayer layerNorm(long[] normalizedShape, double eps, boolean elementwiseAffine) {
        return new LayerNormLayer(normalizedShape, eps, elementwiseAffine);
    }

    /**
     * Returns a Multi-Head Attention layer with default options.
     * @param embedDim total embedding dimension (divisible by {@code numHeads}).
     * @param numHeads number of query attention heads.
     * @return a multi-head attention layer.
     */
    static MultiheadAttentionLayer multiheadAttention(int embedDim, int numHeads) {
        return new MultiheadAttentionLayer(embedDim, numHeads);
    }

    /**
     * Returns a Multi-Head Attention layer configured by the given options.
     * @param options the attention configuration options.
     * @return a multi-head attention layer.
     */
    static MultiheadAttentionLayer multiheadAttention(MultiheadAttentionLayer.Options options) {
        return new MultiheadAttentionLayer(options);
    }

    /**
     * Returns a single-layer unidirectional Minimal GRU (MinGRU) layer.
     * @param inputSize  number of expected features in the input.
     * @param hiddenSize number of features in the hidden state.
     * @return a MinGRU layer.
     */
    static MinGRULayer minGru(int inputSize, int hiddenSize) {
        return new MinGRULayer(inputSize, hiddenSize);
    }

    /**
     * Returns a multi-layer unidirectional Minimal GRU (MinGRU) layer.
     * @param inputSize  number of expected features in the input.
     * @param hiddenSize number of features in the hidden state.
     * @param numLayers  number of stacked recurrent layers.
     * @return a MinGRU layer.
     */
    static MinGRULayer minGru(int inputSize, int hiddenSize, int numLayers) {
        return new MinGRULayer(inputSize, hiddenSize, numLayers);
    }

    /**
     * Returns a Minimal GRU (MinGRU) layer configured by the given options.
     * @param options the MinGRU configuration options.
     * @return a MinGRU layer.
     */
    static MinGRULayer minGru(MinGRULayer.Options options) {
        return new MinGRULayer(options);
    }

    /**
     * Returns a Gated DeltaNet linear-time sequence layer with default options.
     * @param modelDim input and output model dimension.
     * @param numHeads number of value / recurrence heads.
     * @param headDim  key / query head dimension.
     * @return a Gated DeltaNet layer.
     */
    static GatedDeltaNetLayer gatedDeltaNet(int modelDim, int numHeads, int headDim) {
        return new GatedDeltaNetLayer(modelDim, numHeads, headDim);
    }

    /**
     * Returns a Gated DeltaNet linear-time sequence layer configured by the given options.
     * @param options the Gated DeltaNet configuration options.
     * @return a Gated DeltaNet layer.
     */
    static GatedDeltaNetLayer gatedDeltaNet(GatedDeltaNetLayer.Options options) {
        return new GatedDeltaNetLayer(options);
    }

    /**
     * Returns a Mamba-2 Structured State Space Duality (SSD) layer with default options.
     * @param modelDim input and output model dimension.
     * @return a Mamba-2 layer.
     */
    static Mamba2Layer mamba2(int modelDim) {
        return new Mamba2Layer(modelDim);
    }

    /**
     * Returns a Mamba-2 Structured State Space Duality (SSD) layer configured by the given options.
     * @param options the Mamba-2 configuration options.
     * @return a Mamba-2 layer.
     */
    static Mamba2Layer mamba2(Mamba2Layer.Options options) {
        return new Mamba2Layer(options);
    }
}
