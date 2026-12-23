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
package smile.deep;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;

/**
 * Stateless neural network functions, as {@code torch.nn.functional}. They record autograd graphs.
 *
 * @author Haifeng Li
 */
public interface Functional {
    /** How {@link #interpolate} computes the new values. */
    enum Interpolation {
        /** The nearest input value, as OpenCV does. */
        NEAREST,
        /** The nearest input value, with exact pixel centers. */
        NEAREST_EXACT,
        /** Linear, for [batch, channel, length]. */
        LINEAR,
        /** Bilinear, for [batch, channel, height, width]. */
        BILINEAR,
        /** Bicubic, for [batch, channel, height, width]. */
        BICUBIC,
        /** Trilinear, for [batch, channel, depth, height, width]. */
        TRILINEAR,
        /** The average of the covered input values. */
        AREA
    }

    /**
     * Resizes the spatial dimensions of a batch of signals, images or volumes.
     *
     * @param x the input.
     * @param size the output size of each spatial dimension.
     * @param mode the interpolation.
     * @param alignCorners whether the corner values are kept, for linear, bilinear, bicubic and trilinear.
     * @return the result.
     */
    static Tensor interpolate(Tensor x, long[] size, Interpolation mode, boolean alignCorners) {
        return resize(x, size, null, mode, alignCorners);
    }

    /**
     * Scales the spatial dimensions of a batch of signals, images or volumes.
     *
     * @param x the input.
     * @param scales the factor of each spatial dimension.
     * @param mode the interpolation.
     * @param alignCorners whether the corner values are kept.
     * @return the result.
     */
    static Tensor interpolate(Tensor x, double[] scales, Interpolation mode, boolean alignCorners) {
        if (scales.length != x.dim() - 2) {
            throw new IllegalArgumentException(scales.length + " scales for a tensor of " + x.dim() + " dimensions");
        }
        long[] size = new long[scales.length];
        for (int i = 0; i < size.length; i++) {
            size[i] = (long) Math.floor(x.size(i + 2) * scales[i]);
        }
        return resize(x, size, scales, mode, alignCorners);
    }

    private static Tensor resize(Tensor x, long[] size, double[] scales, Interpolation mode, boolean alignCorners) {
        int spatial = size.length;
        int expected = switch (mode) {
            case LINEAR -> 1;
            case BILINEAR, BICUBIC -> 2;
            case TRILINEAR -> 3;
            default -> spatial;
        };
        if (spatial < 1 || spatial > 3 || x.dim() != spatial + 2 || spatial != expected) {
            throw new IllegalArgumentException(mode + " of " + spatial + " spatial dimensions doesn't apply to a tensor of " + x.dim() + " dimensions");
        }
        if (alignCorners && mode != Interpolation.LINEAR && mode != Interpolation.BILINEAR
                && mode != Interpolation.BICUBIC && mode != Interpolation.TRILINEAR) {
            throw new IllegalArgumentException("alignCorners doesn't apply to " + mode);
        }

        List<Object> args = new ArrayList<>();
        args.add(x);
        args.add(size);
        String name = switch (mode) {
            case NEAREST -> switch (spatial) {
                case 1 -> AtenOps.UPSAMPLE_NEAREST1D;
                case 2 -> AtenOps.UPSAMPLE_NEAREST2D;
                default -> AtenOps.UPSAMPLE_NEAREST3D;
            };
            case NEAREST_EXACT -> {
                if (spatial != 2) throw new IllegalArgumentException("NEAREST_EXACT is implemented for images only");
                yield AtenOps.UPSAMPLE_NEAREST_EXACT2D;
            }
            case LINEAR -> AtenOps.UPSAMPLE_LINEAR1D;
            case BILINEAR -> AtenOps.UPSAMPLE_BILINEAR2D;
            case BICUBIC -> AtenOps.UPSAMPLE_BICUBIC2D;
            case TRILINEAR -> AtenOps.UPSAMPLE_TRILINEAR3D;
            case AREA -> switch (spatial) {
                case 1 -> AtenOps.ADAPTIVE_AVG_POOL1D;
                case 2 -> AtenOps.ADAPTIVE_AVG_POOL2D;
                default -> AtenOps.ADAPTIVE_AVG_POOL3D;
            };
        };
        if (mode == Interpolation.LINEAR || mode == Interpolation.BILINEAR
                || mode == Interpolation.BICUBIC || mode == Interpolation.TRILINEAR) {
            args.add(alignCorners);
        }
        // The 1d kernels take one scale, the others one per dimension.
        if (mode != Interpolation.AREA && scales != null) {
            for (double scale : scales) args.add(scale);
        }
        return Aten.oneGrad(name, args.toArray());
    }

    /** How {@link #pad} fills the border. */
    enum Padding {
        /** A constant value. */
        CONSTANT,
        /** The values mirrored at the border, not repeating the edge. */
        REFLECT,
        /** The edge values. */
        REPLICATE,
        /** The values of the other side. */
        CIRCULAR
    }

    /**
     * Pads a tensor. The amounts are pairs of (before, after), from the last dimension backwards.
     *
     * @param x the input.
     * @param padding the pairs of amounts.
     * @param mode how to fill.
     * @param value the value of CONSTANT padding.
     * @return the result.
     */
    static Tensor pad(Tensor x, long[] padding, Padding mode, double value) {
        if (padding.length % 2 != 0 || padding.length / 2 > x.dim()) {
            throw new IllegalArgumentException("Invalid padding of a tensor of " + x.dim() + " dimensions");
        }
        return mode == Padding.CONSTANT
                ? Aten.oneGrad(AtenOps.CONSTANT_PAD_ND, x, padding, value)
                : Aten.oneGrad(AtenOps.PAD, x, padding, mode.name().toLowerCase(Locale.ROOT));
    }

    /**
     * Encodes class indices as one-hot vectors.
     *
     * @param classes the int64 indices.
     * @param numClasses the number of classes, or -1 for the largest index plus 1.
     * @return the int64 encoding, with a new last dimension.
     */
    static Tensor oneHot(Tensor classes, int numClasses) {
        return Aten.oneGrad(AtenOps.ONE_HOT, classes, numClasses);
    }

    /**
     * Scales the vectors along a dimension to unit p-norm.
     *
     * @param x the input.
     * @param p the order of the norm.
     * @param dim the dimension.
     * @param eps the smallest divisor.
     * @return the result.
     */
    static Tensor normalize(Tensor x, double p, int dim, double eps) {
        try (Tensor norm = x.norm(p, dim, true); Tensor bounded = norm.clampMin(eps)) {
            return x.div(bounded);
        }
    }

    /**
     * Returns the cosine similarity of two tensors along a dimension.
     *
     * @param x1 a tensor.
     * @param x2 another tensor.
     * @param dim the dimension.
     * @param eps the smallest norm.
     * @return the result.
     */
    static Tensor cosineSimilarity(Tensor x1, Tensor x2, int dim, double eps) {
        return Aten.oneGrad(AtenOps.COSINE_SIMILARITY, x1, x2, dim, eps);
    }

    /**
     * Returns the p-norm of {@code x1 - x2 + eps} along the last dimension.
     *
     * @param x1 a tensor.
     * @param x2 another tensor.
     * @param p the order of the norm.
     * @param eps a small number.
     * @param keepDim whether to keep the reduced dimension.
     * @return the result.
     */
    static Tensor pairwiseDistance(Tensor x1, Tensor x2, double p, double eps, boolean keepDim) {
        return Aten.oneGrad(AtenOps.PAIRWISE_DISTANCE, x1, x2, p, eps, keepDim);
    }

    /**
     * Applies a linear transformation.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @return the result.
     */
    static Tensor linear(Tensor x, Tensor weight, Tensor bias) {
        return Aten.oneGrad(AtenOps.LINEAR, x, weight, bias);
    }

    /**
     * Applies a bilinear transformation.
     *
     * @param x1 the first input.
     * @param x2 the second input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @return the result.
     */
    static Tensor bilinear(Tensor x1, Tensor x2, Tensor weight, Tensor bias) {
        return Aten.oneGrad(AtenOps.BILINEAR, x1, x2, weight, bias);
    }

    /**
     * Applies a 1d convolution.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @param stride the stride per spatial dimension.
     * @param padding the zero padding per spatial dimension.
     * @param dilation the dilation per spatial dimension.
     * @param groups the number of groups.
     * @return the result.
     */
    static Tensor conv1d(Tensor x, Tensor weight, Tensor bias, long[] stride, long[] padding, long[] dilation, long groups) {
        return Aten.oneGrad(AtenOps.CONV1D, x, weight, bias, stride, padding, dilation, groups);
    }

    /**
     * Applies a 1d transposed convolution.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @param stride the stride per spatial dimension.
     * @param padding the zero padding per spatial dimension.
     * @param outputPadding the size added to one side of the output.
     * @param groups the number of groups.
     * @param dilation the dilation per spatial dimension.
     * @return the result.
     */
    static Tensor convTranspose1d(Tensor x, Tensor weight, Tensor bias, long[] stride, long[] padding, long[] outputPadding, long groups, long[] dilation) {
        return Aten.oneGrad(AtenOps.CONV_TRANSPOSE1D, x, weight, bias, stride, padding, outputPadding, groups, dilation);
    }

    /**
     * Applies a 2d convolution.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @param stride the stride per spatial dimension.
     * @param padding the zero padding per spatial dimension.
     * @param dilation the dilation per spatial dimension.
     * @param groups the number of groups.
     * @return the result.
     */
    static Tensor conv2d(Tensor x, Tensor weight, Tensor bias, long[] stride, long[] padding, long[] dilation, long groups) {
        return Aten.oneGrad(AtenOps.CONV2D, x, weight, bias, stride, padding, dilation, groups);
    }

    /**
     * Applies a 2d transposed convolution.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @param stride the stride per spatial dimension.
     * @param padding the zero padding per spatial dimension.
     * @param outputPadding the size added to one side of the output.
     * @param groups the number of groups.
     * @param dilation the dilation per spatial dimension.
     * @return the result.
     */
    static Tensor convTranspose2d(Tensor x, Tensor weight, Tensor bias, long[] stride, long[] padding, long[] outputPadding, long groups, long[] dilation) {
        return Aten.oneGrad(AtenOps.CONV_TRANSPOSE2D_INPUT, x, weight, bias, stride, padding, outputPadding, groups, dilation);
    }

    /**
     * Applies a 3d convolution.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @param stride the stride per spatial dimension.
     * @param padding the zero padding per spatial dimension.
     * @param dilation the dilation per spatial dimension.
     * @param groups the number of groups.
     * @return the result.
     */
    static Tensor conv3d(Tensor x, Tensor weight, Tensor bias, long[] stride, long[] padding, long[] dilation, long groups) {
        return Aten.oneGrad(AtenOps.CONV3D, x, weight, bias, stride, padding, dilation, groups);
    }

    /**
     * Applies a 3d transposed convolution.
     *
     * @param x the input.
     * @param weight the weights.
     * @param bias the bias, or null.
     * @param stride the stride per spatial dimension.
     * @param padding the zero padding per spatial dimension.
     * @param outputPadding the size added to one side of the output.
     * @param groups the number of groups.
     * @param dilation the dilation per spatial dimension.
     * @return the result.
     */
    static Tensor convTranspose3d(Tensor x, Tensor weight, Tensor bias, long[] stride, long[] padding, long[] outputPadding, long groups, long[] dilation) {
        return Aten.oneGrad(AtenOps.CONV_TRANSPOSE3D_INPUT, x, weight, bias, stride, padding, outputPadding, groups, dilation);
    }

    /**
     * Applies 1d max pooling.
     *
     * @param x the input.
     * @param kernel the window size per spatial dimension.
     * @param stride the step per spatial dimension.
     * @param padding the padding per spatial dimension.
     * @param dilation the dilation per spatial dimension.
     * @param ceilMode whether to round the output size up.
     * @return the result.
     */
    static Tensor maxPool1d(Tensor x, long[] kernel, long[] stride, long[] padding, long[] dilation, boolean ceilMode) {
        return Aten.oneGrad(AtenOps.MAX_POOL1D, x, kernel, stride, padding, dilation, ceilMode);
    }

    /**
     * Applies 1d average pooling.
     *
     * @param x the input.
     * @param kernel the window size per spatial dimension.
     * @param stride the step per spatial dimension.
     * @param padding the padding per spatial dimension.
     * @param ceilMode whether to round the output size up.
     * @param countIncludePad whether the padding counts in the average.
     * @return the result.
     */
    static Tensor avgPool1d(Tensor x, long[] kernel, long[] stride, long[] padding, boolean ceilMode, boolean countIncludePad) {
        return Aten.oneGrad(AtenOps.AVG_POOL1D, x, kernel, stride, padding, ceilMode, countIncludePad);
    }

    /**
     * Applies 1d average pooling to a given output size.
     *
     * @param x the input.
     * @param size the output size per spatial dimension.
     * @return the result.
     */
    static Tensor adaptiveAvgPool1d(Tensor x, long... size) {
        return Aten.oneGrad(AtenOps.ADAPTIVE_AVG_POOL1D, x, size);
    }

    /**
     * Applies 1d max pooling to a given output size.
     *
     * @param x the input.
     * @param size the output size per spatial dimension.
     * @return the result.
     */
    static Tensor adaptiveMaxPool1d(Tensor x, long... size) {
        Tensor[] out = Aten.callGrad(AtenOps.ADAPTIVE_MAX_POOL1D, x, size);
        for (int i = 1; i < out.length; i++) out[i].close();
        return out[0];
    }

    /**
     * Applies 2d max pooling.
     *
     * @param x the input.
     * @param kernel the window size per spatial dimension.
     * @param stride the step per spatial dimension.
     * @param padding the padding per spatial dimension.
     * @param dilation the dilation per spatial dimension.
     * @param ceilMode whether to round the output size up.
     * @return the result.
     */
    static Tensor maxPool2d(Tensor x, long[] kernel, long[] stride, long[] padding, long[] dilation, boolean ceilMode) {
        return Aten.oneGrad(AtenOps.MAX_POOL2D, x, kernel, stride, padding, dilation, ceilMode);
    }

    /**
     * Applies 2d average pooling.
     *
     * @param x the input.
     * @param kernel the window size per spatial dimension.
     * @param stride the step per spatial dimension.
     * @param padding the padding per spatial dimension.
     * @param ceilMode whether to round the output size up.
     * @param countIncludePad whether the padding counts in the average.
     * @return the result.
     */
    static Tensor avgPool2d(Tensor x, long[] kernel, long[] stride, long[] padding, boolean ceilMode, boolean countIncludePad) {
        return Aten.oneGrad(AtenOps.AVG_POOL2D, x, kernel, stride, padding, ceilMode, countIncludePad);
    }

    /**
     * Applies 2d average pooling to a given output size.
     *
     * @param x the input.
     * @param size the output size per spatial dimension.
     * @return the result.
     */
    static Tensor adaptiveAvgPool2d(Tensor x, long... size) {
        return Aten.oneGrad(AtenOps.ADAPTIVE_AVG_POOL2D, x, size);
    }

    /**
     * Applies 2d max pooling to a given output size.
     *
     * @param x the input.
     * @param size the output size per spatial dimension.
     * @return the result.
     */
    static Tensor adaptiveMaxPool2d(Tensor x, long... size) {
        Tensor[] out = Aten.callGrad(AtenOps.ADAPTIVE_MAX_POOL2D, x, size);
        for (int i = 1; i < out.length; i++) out[i].close();
        return out[0];
    }

    /**
     * Applies 3d max pooling.
     *
     * @param x the input.
     * @param kernel the window size per spatial dimension.
     * @param stride the step per spatial dimension.
     * @param padding the padding per spatial dimension.
     * @param dilation the dilation per spatial dimension.
     * @param ceilMode whether to round the output size up.
     * @return the result.
     */
    static Tensor maxPool3d(Tensor x, long[] kernel, long[] stride, long[] padding, long[] dilation, boolean ceilMode) {
        return Aten.oneGrad(AtenOps.MAX_POOL3D, x, kernel, stride, padding, dilation, ceilMode);
    }

    /**
     * Applies 3d average pooling.
     *
     * @param x the input.
     * @param kernel the window size per spatial dimension.
     * @param stride the step per spatial dimension.
     * @param padding the padding per spatial dimension.
     * @param ceilMode whether to round the output size up.
     * @param countIncludePad whether the padding counts in the average.
     * @return the result.
     */
    static Tensor avgPool3d(Tensor x, long[] kernel, long[] stride, long[] padding, boolean ceilMode, boolean countIncludePad) {
        return Aten.oneGrad(AtenOps.AVG_POOL3D, x, kernel, stride, padding, ceilMode, countIncludePad);
    }

    /**
     * Applies 3d average pooling to a given output size.
     *
     * @param x the input.
     * @param size the output size per spatial dimension.
     * @return the result.
     */
    static Tensor adaptiveAvgPool3d(Tensor x, long... size) {
        return Aten.oneGrad(AtenOps.ADAPTIVE_AVG_POOL3D, x, size);
    }

    /**
     * Applies 3d max pooling to a given output size.
     *
     * @param x the input.
     * @param size the output size per spatial dimension.
     * @return the result.
     */
    static Tensor adaptiveMaxPool3d(Tensor x, long... size) {
        Tensor[] out = Aten.callGrad(AtenOps.ADAPTIVE_MAX_POOL3D, x, size);
        for (int i = 1; i < out.length; i++) out[i].close();
        return out[0];
    }

    /**
     * Samples an input at the positions of a grid, whose coordinates are in [-1, 1].
     *
     * @param x the input.
     * @param grid the positions, [batch, height, width, 2] for images.
     * @param mode "bilinear", "nearest" or "bicubic".
     * @param paddingMode "zeros", "border" or "reflection", for positions outside.
     * @param alignCorners whether -1 and 1 are the centers of the corner pixels.
     * @return the result.
     */
    static Tensor gridSample(Tensor x, Tensor grid, String mode, String paddingMode, boolean alignCorners) {
        int interpolation = switch (mode) {
            case "bilinear" -> 0;
            case "nearest" -> 1;
            case "bicubic" -> 2;
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        };
        int padding = switch (paddingMode) {
            case "zeros" -> 0;
            case "border" -> 1;
            case "reflection" -> 2;
            default -> throw new IllegalArgumentException("Unknown padding mode: " + paddingMode);
        };
        return Aten.oneGrad(AtenOps.GRID_SAMPLER, x, grid, interpolation, padding, alignCorners);
    }

    /**
     * Returns the sampling grid of affine transformations, for {@link #gridSample}.
     *
     * @param theta the matrices, [batch, 2, 3] for images.
     * @param size the output shape, [batch, channel, height, width] for images.
     * @param alignCorners as in gridSample.
     * @return the result.
     */
    static Tensor affineGrid(Tensor theta, long[] size, boolean alignCorners) {
        return Aten.oneGrad(AtenOps.AFFINE_GRID_GENERATOR, theta, size, alignCorners);
    }

    /**
     * Extracts the sliding blocks of a batch of images as columns.
     *
     * @param x the input.
     * @param kernel the block size [height, width].
     * @param dilation the dilation.
     * @param padding the padding.
     * @param stride the step.
     * @return [batch, channel * blockSize, blocks].
     */
    static Tensor unfold(Tensor x, long[] kernel, long[] dilation, long[] padding, long[] stride) {
        return Aten.oneGrad(AtenOps.IM2COL, x, kernel, dilation, padding, stride);
    }

    /**
     * Sums sliding blocks back into images, the inverse layout of {@link #unfold}.
     *
     * @param x the input.
     * @param outputSize the image size [height, width].
     * @param kernel the block size [height, width].
     * @param dilation the dilation.
     * @param padding the padding.
     * @param stride the step.
     * @return the images.
     */
    static Tensor fold(Tensor x, long[] outputSize, long[] kernel, long[] dilation, long[] padding, long[] stride) {
        return Aten.oneGrad(AtenOps.COL2IM, x, outputSize, kernel, dilation, padding, stride);
    }

    /**
     * Rearranges channels into space.
     *
     * @param x the input.
     * @param factor the upscaling factor.
     * @return the result.
     */
    static Tensor pixelShuffle(Tensor x, int factor) {
        return Aten.oneGrad(AtenOps.PIXEL_SHUFFLE, x, factor);
    }

    /**
     * Rearranges space into channels.
     *
     * @param x the input.
     * @param factor the downscaling factor.
     * @return the result.
     */
    static Tensor pixelUnshuffle(Tensor x, int factor) {
        return Aten.oneGrad(AtenOps.PIXEL_UNSHUFFLE, x, factor);
    }

    /**
     * Normalizes each channel over the batch.
     *
     * @param x the input.
     * @param weight the scale, or null.
     * @param bias the shift, or null.
     * @param runningMean the running mean, updated in training, or null.
     * @param runningVar the running variance, or null.
     * @param training whether to use the batch statistics.
     * @param momentum the weight of the batch in the running statistics.
     * @param eps added to the variance.
     * @return the result.
     */
    static Tensor batchNorm(Tensor x, Tensor weight, Tensor bias, Tensor runningMean, Tensor runningVar, boolean training, double momentum, double eps) {
        return Aten.oneGrad(AtenOps.BATCH_NORM, x, weight, bias, runningMean, runningVar, training, momentum, eps, true);
    }

    /**
     * Normalizes each channel of each sample.
     *
     * @param x the input.
     * @param weight the scale, or null.
     * @param bias the shift, or null.
     * @param runningMean the running mean, or null.
     * @param runningVar the running variance, or null.
     * @param useInputStats whether to use the statistics of the sample.
     * @param momentum the weight of the sample in the running statistics.
     * @param eps added to the variance.
     * @return the result.
     */
    static Tensor instanceNorm(Tensor x, Tensor weight, Tensor bias, Tensor runningMean, Tensor runningVar, boolean useInputStats, double momentum, double eps) {
        return Aten.oneGrad(AtenOps.INSTANCE_NORM, x, weight, bias, runningMean, runningVar, useInputStats, momentum, eps, true);
    }

    /**
     * Normalizes the last dimensions of each sample.
     *
     * @param x the input.
     * @param shape the normalized dimensions.
     * @param weight the scale, or null.
     * @param bias the shift, or null.
     * @param eps added to the variance.
     * @return the result.
     */
    static Tensor layerNorm(Tensor x, long[] shape, Tensor weight, Tensor bias, double eps) {
        return Aten.oneGrad(AtenOps.LAYER_NORM, x, shape, weight, bias, eps);
    }

    /**
     * Normalizes groups of channels of each sample.
     *
     * @param x the input.
     * @param groups the number of groups.
     * @param weight the scale, or null.
     * @param bias the shift, or null.
     * @param eps added to the variance.
     * @return the result.
     */
    static Tensor groupNorm(Tensor x, int groups, Tensor weight, Tensor bias, double eps) {
        return Aten.oneGrad(AtenOps.GROUP_NORM, x, groups, weight, bias, eps);
    }

    /**
     * Zeroes whole channels of 1d feature maps at random.
     *
     * @param x the input.
     * @param p the probability of zeroing.
     * @param training whether to apply it.
     * @return the result.
     */
    static Tensor dropout1d(Tensor x, double p, boolean training) {
        return Aten.oneGrad(AtenOps.FEATURE_DROPOUT, x, p, training);
    }

    /**
     * Zeroes whole channels of 2d feature maps at random.
     *
     * @param x the input.
     * @param p the probability of zeroing.
     * @param training whether to apply it.
     * @return the result.
     */
    static Tensor dropout2d(Tensor x, double p, boolean training) {
        return Aten.oneGrad(AtenOps.FEATURE_DROPOUT, x, p, training);
    }

    /**
     * Zeroes whole channels of 3d feature maps at random.
     *
     * @param x the input.
     * @param p the probability of zeroing.
     * @param training whether to apply it.
     * @return the result.
     */
    static Tensor dropout3d(Tensor x, double p, boolean training) {
        return Aten.oneGrad(AtenOps.FEATURE_DROPOUT, x, p, training);
    }

    /**
     * Dropout that keeps the mean and variance of SELU activations.
     *
     * @param x the input.
     * @param p the probability of zeroing.
     * @param training whether to apply it.
     * @return the result.
     */
    static Tensor alphaDropout(Tensor x, double p, boolean training) {
        return Aten.oneGrad(AtenOps.ALPHA_DROPOUT, x, p, training);
    }

    /**
     * Draws from the Gumbel-softmax distribution along the last dimension.
     *
     * @param logits the unnormalized log probabilities.
     * @param tau the temperature.
     * @param hard whether to return one-hot samples.
     * @return the result.
     */
    static Tensor gumbelSoftmax(Tensor logits, double tau, boolean hard) {
        try (Tensor uniform = Tensor.rand(logits.shape()).to(logits.device(), logits.dtype());
             Tensor bounded = uniform.clampMin(1E-20);
             Tensor gumbel = bounded.log().neg_().clampMin(1E-20).log().neg_();
             Tensor scaled = logits.add(gumbel).div((float) tau)) {
            Tensor soft = scaled.softmax(-1);
            if (!hard) return soft;
            // One-hot forward, the gradient of the soft sample backward.
            try (soft; Tensor index = soft.argmax(-1, true); Tensor zeros = logits.newZeros(logits.shape());
                 Tensor oneHot = zeros.scatter(-1, index, 1.0); Tensor detached = soft.detach();
                 Tensor difference = oneHot.sub(detached)) {
                return difference.add(soft);
            }
        }
    }

    /**
     * Sums, averages or takes the maximum of bags of embeddings.
     *
     * @param weight the embeddings.
     * @param indices the indices of all bags.
     * @param offsets where each bag starts.
     * @param mode "sum", "mean" or "max".
     * @return one embedding per bag.
     */
    static Tensor embeddingBag(Tensor weight, Tensor indices, Tensor offsets, String mode) {
        int reduction = switch (mode) {
            case "sum" -> 0;
            case "mean" -> 1;
            case "max" -> 2;
            default -> throw new IllegalArgumentException("Unknown mode: " + mode);
        };
        Tensor[] out = Aten.callGrad(AtenOps.EMBEDDING_BAG, weight, indices, offsets, false, reduction);
        for (int i = 1; i < out.length; i++) out[i].close();
        return out[0];
    }

    /**
     * Binary cross entropy of probabilities.
     *
     * @param input the prediction.
     * @param target the target.
     * @param weight the weights, or null.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor binaryCrossEntropy(Tensor input, Tensor target, Tensor weight, Reduction reduction) {
        return Aten.oneGrad(AtenOps.BINARY_CROSS_ENTROPY, input, target, weight, reduction.code());
    }

    /**
     * Binary cross entropy of logits.
     *
     * @param input the prediction.
     * @param target the target.
     * @param weight the weights, or null.
     * @param posWeight the weights of positives, or null.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor binaryCrossEntropyWithLogits(Tensor input, Tensor target, Tensor weight, Tensor posWeight, Reduction reduction) {
        return Aten.oneGrad(AtenOps.BINARY_CROSS_ENTROPY_WITH_LOGITS, input, target, weight, posWeight, reduction.code());
    }

    /**
     * Squared error.
     *
     * @param input the prediction.
     * @param target the target.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor mseLoss(Tensor input, Tensor target, Reduction reduction) {
        return Aten.oneGrad(AtenOps.MSE_LOSS, input, target, reduction.code());
    }

    /**
     * Absolute error.
     *
     * @param input the prediction.
     * @param target the target.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor l1Loss(Tensor input, Tensor target, Reduction reduction) {
        return Aten.oneGrad(AtenOps.L1_LOSS, input, target, reduction.code());
    }

    /**
     * Smooth L1 loss.
     *
     * @param input the prediction.
     * @param target the target.
     * @param beta where it turns from quadratic to linear.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor smoothL1Loss(Tensor input, Tensor target, double beta, Reduction reduction) {
        return Aten.oneGrad(AtenOps.SMOOTH_L1_LOSS, input, target, reduction.code(), beta);
    }

    /**
     * Huber loss.
     *
     * @param input the prediction.
     * @param target the target.
     * @param delta where it turns from quadratic to linear.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor huberLoss(Tensor input, Tensor target, double delta, Reduction reduction) {
        return Aten.oneGrad(AtenOps.HUBER_LOSS, input, target, reduction.code(), delta);
    }

    /**
     * Negative log likelihood of log probabilities.
     *
     * @param input the prediction.
     * @param target the target.
     * @param weight the weight of each class, or null.
     * @param ignoreIndex the target to ignore.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor nllLoss(Tensor input, Tensor target, Tensor weight, long ignoreIndex, Reduction reduction) {
        return Aten.oneGrad(AtenOps.NLL_LOSS, input, target, weight, reduction.code(), ignoreIndex);
    }

    /**
     * Cross entropy of logits.
     *
     * @param input the prediction.
     * @param target the target.
     * @param weight the weight of each class, or null.
     * @param ignoreIndex the target to ignore.
     * @param labelSmoothing the share of the uniform distribution in the target.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor crossEntropy(Tensor input, Tensor target, Tensor weight, long ignoreIndex, double labelSmoothing, Reduction reduction) {
        return Aten.oneGrad(AtenOps.CROSS_ENTROPY_LOSS, input, target, weight, reduction.code(), ignoreIndex, labelSmoothing);
    }

    /**
     * Kullback-Leibler divergence, of log probabilities from a target distribution.
     *
     * @param input the prediction.
     * @param target the target.
     * @param logTarget whether the target is in log space.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor klDiv(Tensor input, Tensor target, boolean logTarget, Reduction reduction) {
        return Aten.oneGrad(AtenOps.KL_DIV, input, target, reduction.code(), logTarget);
    }

    /**
     * Hinge embedding loss.
     *
     * @param input the prediction.
     * @param target the target.
     * @param margin the margin.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor hingeEmbeddingLoss(Tensor input, Tensor target, double margin, Reduction reduction) {
        return Aten.oneGrad(AtenOps.HINGE_EMBEDDING_LOSS, input, target, margin, reduction.code());
    }

    /**
     * Margin ranking loss.
     *
     * @param x1 the first score.
     * @param x2 the second score.
     * @param target the target.
     * @param margin the margin.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor marginRankingLoss(Tensor x1, Tensor x2, Tensor target, double margin, Reduction reduction) {
        return Aten.oneGrad(AtenOps.MARGIN_RANKING_LOSS, x1, x2, target, margin, reduction.code());
    }

    /**
     * Triplet margin loss.
     *
     * @param anchor the anchors.
     * @param positive the similar samples.
     * @param negative the other samples.
     * @param margin the margin.
     * @param p the order of the distance.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor tripletMarginLoss(Tensor anchor, Tensor positive, Tensor negative, double margin, double p, Reduction reduction) {
        return Aten.oneGrad(AtenOps.TRIPLET_MARGIN_LOSS, anchor, positive, negative, margin, p, 1E-6, false, reduction.code());
    }

    /**
     * Cosine embedding loss.
     *
     * @param x1 a tensor.
     * @param x2 another tensor.
     * @param target 1 for similar pairs, -1 otherwise.
     * @param margin the margin.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor cosineEmbeddingLoss(Tensor x1, Tensor x2, Tensor target, double margin, Reduction reduction) {
        return Aten.oneGrad(AtenOps.COSINE_EMBEDDING_LOSS, x1, x2, target, margin, reduction.code());
    }

    /**
     * Two-class logistic loss with targets of 1 and -1.
     *
     * @param input the prediction.
     * @param target the target.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor softMarginLoss(Tensor input, Tensor target, Reduction reduction) {
        return Aten.oneGrad(AtenOps.SOFT_MARGIN_LOSS, input, target, reduction.code());
    }

    /**
     * Poisson negative log likelihood.
     *
     * @param input the prediction.
     * @param target the target.
     * @param logInput whether the input is the logarithm of the rate.
     * @param full whether to add the Stirling approximation.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor poissonNllLoss(Tensor input, Tensor target, boolean logInput, boolean full, Reduction reduction) {
        return Aten.oneGrad(AtenOps.POISSON_NLL_LOSS, input, target, logInput, full, 1E-8, reduction.code());
    }

    /**
     * Gaussian negative log likelihood, without the constant term.
     *
     * @param input the prediction.
     * @param target the target.
     * @param variance the predicted variance.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor gaussianNllLoss(Tensor input, Tensor target, Tensor variance, Reduction reduction) {
        try (Tensor bounded = variance.clampMin(1E-6); Tensor error = input.sub(target); Tensor squared = error.square();
             Tensor ratio = squared.div(bounded); Tensor log = bounded.log(); Tensor sum = log.add(ratio)) {
            return reduction.apply(sum.mul(0.5f));
        }
    }

    /**
     * The mean over the classes of binary cross entropy of logits, for multi-label targets.
     *
     * @param input the prediction.
     * @param target the target.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor multilabelSoftMarginLoss(Tensor input, Tensor target, Reduction reduction) {
        try (Tensor losses = Aten.oneGrad(AtenOps.BINARY_CROSS_ENTROPY_WITH_LOGITS, input, target, null, null, Reduction.NONE.code());
             Tensor sample = losses.mean(-1, false)) {
            return reduction == Reduction.NONE ? sample.copy() : reduction.apply(sample);
        }
    }

    /**
     * Multi-class hinge loss.
     *
     * @param input the scores [batch, class].
     * @param target the classes [batch].
     * @param p the power of the hinge, 1 or 2.
     * @param margin the margin.
     * @param weight the weight of each class, or null.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static Tensor multiMarginLoss(Tensor input, Tensor target, int p, double margin, Tensor weight, Reduction reduction) {
        return Aten.oneGrad(AtenOps.MULTI_MARGIN_LOSS, input, target, p, margin, weight, reduction.code());
    }

    /**
     * Connectionist temporal classification loss.
     *
     * @param logProbs the log probabilities [time, batch, class].
     * @param targets the label sequences [batch, length], or all of them concatenated.
     * @param inputLengths the number of time steps of each sample.
     * @param targetLengths the number of labels of each sample.
     * @param blank the class of the blank label.
     * @param reduction how to reduce the losses. The mean divides each loss by its target length.
     * @param zeroInfinity whether to turn infinite losses, of targets too long for their input, to zero.
     * @return the loss.
     */
    static Tensor ctcLoss(Tensor logProbs, Tensor targets, long[] inputLengths, long[] targetLengths,
                          int blank, Reduction reduction, boolean zeroInfinity) {
        return Aten.oneGrad(AtenOps.CTC_LOSS_INTLIST, logProbs, targets, inputLengths, targetLengths,
                blank, reduction.code(), zeroInfinity);
    }
}
