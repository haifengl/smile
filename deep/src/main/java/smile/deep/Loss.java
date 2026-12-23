
package smile.deep;

import java.util.function.BiFunction;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * Loss functions of a prediction and a target. The factories without arguments follow the
 * defaults of PyTorch, which reduce to the mean. A weight tensor given to a factory must be on
 * the device of the predictions, and live as long as the loss is used.
 *
 * <p>Losses of more than two tensors are {@link MultiLoss}.
 *
 * @author Haifeng Li
 */
public interface Loss extends BiFunction<Tensor, Tensor, Tensor> {
    /**
     * Options of {@link #crossEntropy(CrossEntropyOptions)}.
     *
     * @param weight the weight of each class, or null.
     * @param ignoreIndex the target to ignore.
     * @param labelSmoothing the share of the uniform distribution in the target.
     * @param reduction how to reduce the losses.
     */
    record CrossEntropyOptions(Tensor weight, long ignoreIndex, double labelSmoothing, Reduction reduction) {
        /**
         * Returns the defaults of PyTorch.
         * @return the options.
         */
        public static CrossEntropyOptions defaults() {
            return new CrossEntropyOptions(null, -100, 0.0, Reduction.MEAN);
        }

        /**
         * Sets the class weights.
         * @param value the weights.
         * @return the options.
         */
        public CrossEntropyOptions withWeight(Tensor value) {
            return new CrossEntropyOptions(value, ignoreIndex, labelSmoothing, reduction);
        }

        /**
         * Sets the target to ignore.
         * @param value the target.
         * @return the options.
         */
        public CrossEntropyOptions withIgnoreIndex(long value) {
            return new CrossEntropyOptions(weight, value, labelSmoothing, reduction);
        }

        /**
         * Sets the label smoothing.
         * @param value the share.
         * @return the options.
         */
        public CrossEntropyOptions withLabelSmoothing(double value) {
            return new CrossEntropyOptions(weight, ignoreIndex, value, reduction);
        }

        /**
         * Sets the reduction.
         * @param value the reduction.
         * @return the options.
         */
        public CrossEntropyOptions withReduction(Reduction value) {
            return new CrossEntropyOptions(weight, ignoreIndex, labelSmoothing, value);
        }
    }

    /**
     * Options of {@link #nll(NllOptions)}.
     *
     * @param weight the weight of each class, or null.
     * @param ignoreIndex the target to ignore.
     * @param reduction how to reduce the losses.
     */
    record NllOptions(Tensor weight, long ignoreIndex, Reduction reduction) {
        /**
         * Returns the defaults of PyTorch.
         * @return the options.
         */
        public static NllOptions defaults() {
            return new NllOptions(null, -100, Reduction.MEAN);
        }

        /**
         * Sets the class weights.
         * @param value the weights.
         * @return the options.
         */
        public NllOptions withWeight(Tensor value) {
            return new NllOptions(value, ignoreIndex, reduction);
        }

        /**
         * Sets the target to ignore.
         * @param value the target.
         * @return the options.
         */
        public NllOptions withIgnoreIndex(long value) {
            return new NllOptions(weight, value, reduction);
        }

        /**
         * Sets the reduction.
         * @param value the reduction.
         * @return the options.
         */
        public NllOptions withReduction(Reduction value) {
            return new NllOptions(weight, ignoreIndex, value);
        }
    }

    /**
     * Options of {@link #bceWithLogits(BceWithLogitsOptions)}.
     *
     * @param weight the weights of the elements, or null.
     * @param posWeight the weights of the positives of each class, or null.
     * @param reduction how to reduce the losses.
     */
    record BceWithLogitsOptions(Tensor weight, Tensor posWeight, Reduction reduction) {
        /**
         * Returns the defaults of PyTorch.
         * @return the options.
         */
        public static BceWithLogitsOptions defaults() {
            return new BceWithLogitsOptions(null, null, Reduction.MEAN);
        }

        /**
         * Sets the element weights.
         * @param value the weights.
         * @return the options.
         */
        public BceWithLogitsOptions withWeight(Tensor value) {
            return new BceWithLogitsOptions(value, posWeight, reduction);
        }

        /**
         * Sets the weights of positives.
         * @param value the weights.
         * @return the options.
         */
        public BceWithLogitsOptions withPosWeight(Tensor value) {
            return new BceWithLogitsOptions(weight, value, reduction);
        }

        /**
         * Sets the reduction.
         * @param value the reduction.
         * @return the options.
         */
        public BceWithLogitsOptions withReduction(Reduction value) {
            return new BceWithLogitsOptions(weight, posWeight, value);
        }
    }

    /**
     * Mean Absolute Error (L1) Loss Function.
     * @return the loss functor.
     */
    static Loss l1() {
        return l1(Reduction.MEAN);
    }

    /**
     * Mean Absolute Error (L1) Loss Function.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss l1(Reduction reduction) {
        return (input, target) -> Functional.l1Loss(input, target, reduction);
    }

    /**
     * Mean Squared Error (L2) Loss Function.
     * @return the loss functor.
     */
    static Loss mse() {
        return mse(Reduction.MEAN);
    }

    /**
     * Mean Squared Error (L2) Loss Function.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss mse(Reduction reduction) {
        return (input, target) -> Functional.mseLoss(input, target, reduction);
    }

    /**
     * Negative Log-Likelihood Loss Function of log probabilities.
     * @return the loss functor.
     */
    static Loss nll() {
        return nll(NllOptions.defaults());
    }

    /**
     * Negative Log-Likelihood Loss Function of log probabilities.
     * @param options the options.
     * @return the loss functor.
     */
    static Loss nll(NllOptions options) {
        return (input, target) -> Functional.nllLoss(input, target,
                options.weight(), options.ignoreIndex(), options.reduction());
    }

    /**
     * Cross Entropy Loss Function of logits. The target is the class indices, or the
     * probabilities of the classes, of the shape of the input.
     * @return the loss functor.
     */
    static Loss crossEntropy() {
        return crossEntropy(CrossEntropyOptions.defaults());
    }

    /**
     * Cross Entropy Loss Function of logits.
     * @param options the options.
     * @return the loss functor.
     */
    static Loss crossEntropy(CrossEntropyOptions options) {
        return (input, target) -> Functional.crossEntropy(input, target,
                options.weight(), options.ignoreIndex(), options.labelSmoothing(), options.reduction());
    }

    /**
     * Hinge Embedding Loss Function.
     * @return the loss functor.
     */
    static Loss hingeEmbedding() {
        return hingeEmbedding(1.0, Reduction.MEAN);
    }

    /**
     * Hinge Embedding Loss Function.
     * @param margin the margin.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss hingeEmbedding(double margin, Reduction reduction) {
        return (input, target) -> Functional.hingeEmbeddingLoss(input, target, margin, reduction);
    }

    /**
     * Binary Cross-Entropy Loss Function. Measures the binary cross-entropy
     * between the target and the input probabilities. Input should be in [0,1].
     * @return the loss functor.
     */
    static Loss bce() {
        return bce(null, Reduction.MEAN);
    }

    /**
     * Binary Cross-Entropy Loss Function of probabilities.
     * @param weight the weights of the elements, or null.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss bce(Tensor weight, Reduction reduction) {
        return (input, target) -> Functional.binaryCrossEntropy(input, target, weight, reduction);
    }

    /**
     * Binary Cross-Entropy with Logits Loss Function. Combines a sigmoid
     * activation and binary cross-entropy in a numerically stable way.
     * @return the loss functor.
     */
    static Loss bceWithLogits() {
        return bceWithLogits(BceWithLogitsOptions.defaults());
    }

    /**
     * Binary Cross-Entropy with Logits Loss Function.
     * @param options the options.
     * @return the loss functor.
     */
    static Loss bceWithLogits(BceWithLogitsOptions options) {
        return (input, target) -> Functional.binaryCrossEntropyWithLogits(input, target,
                options.weight(), options.posWeight(), options.reduction());
    }

    /**
     * Smooth L1 (Huber) Loss Function. Uses a squared term if the absolute
     * element-wise error falls below beta (default 1) and an L1 term otherwise.
     * This is less sensitive to outliers than MSE and avoids the gradient
     * discontinuity of plain MAE.
     * @return the loss functor.
     */
    static Loss smoothL1() {
        return smoothL1(1.0, Reduction.MEAN);
    }

    /**
     * Smooth L1 Loss Function.
     * @param beta where it turns from quadratic to linear.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss smoothL1(double beta, Reduction reduction) {
        return (input, target) -> Functional.smoothL1Loss(input, target, beta, reduction);
    }

    /**
     * Huber Loss Function. Equivalent to smooth L1 when delta = 1.
     * @param delta the threshold at which to change between L1 and L2.
     * @return the loss functor.
     */
    static Loss huber(double delta) {
        return huber(delta, Reduction.MEAN);
    }

    /**
     * Huber Loss Function.
     * @param delta the threshold at which to change between L1 and L2.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss huber(double delta, Reduction reduction) {
        return (input, target) -> Functional.huberLoss(input, target, delta, reduction);
    }

    /**
     * Kullback-Leibler Divergence Loss Function of log probabilities.
     * @return the loss functor.
     */
    static Loss kl() {
        return kl(false, Reduction.MEAN);
    }

    /**
     * Kullback-Leibler Divergence Loss Function of log probabilities. The mean is over the
     * elements: for the mean over the batch, divide the sum by the batch size.
     * @param logTarget whether the target is in log space.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss kl(boolean logTarget, Reduction reduction) {
        return (input, target) -> Functional.klDiv(input, target, logTarget, reduction);
    }

    /**
     * Poisson negative log likelihood.
     * @param logInput whether the input is the logarithm of the rate.
     * @param full whether to add the Stirling approximation.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss poissonNll(boolean logInput, boolean full, Reduction reduction) {
        return (input, target) -> Functional.poissonNllLoss(input, target, logInput, full, reduction);
    }

    /**
     * Two-class logistic loss with targets of 1 and -1.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss softMargin(Reduction reduction) {
        return (input, target) -> Functional.softMarginLoss(input, target, reduction);
    }

    /**
     * Binary logistic loss of several labels, averaged over the labels of each sample.
     * @param reduction how to reduce the losses of the samples.
     * @return the loss functor.
     */
    static Loss multiLabelSoftMargin(Reduction reduction) {
        return (input, target) -> Functional.multilabelSoftMarginLoss(input, target, reduction);
    }

    /**
     * Multi-class hinge loss.
     * @param p the power of the hinge, 1 or 2.
     * @param margin the margin.
     * @param weight the weight of each class, or null.
     * @param reduction how to reduce the losses.
     * @return the loss functor.
     */
    static Loss multiMargin(int p, double margin, Tensor weight, Reduction reduction) {
        return (input, target) -> Functional.multiMarginLoss(input, target, p, margin, weight, reduction);
    }

    /**
     * Gaussian negative log likelihood of (mean, target, variance).
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static MultiLoss gaussianNll(Reduction reduction) {
        return inputs -> {
            require(inputs, 3);
            return Functional.gaussianNllLoss(inputs[0], inputs[1], inputs[2], reduction);
        };
    }

    /**
     * Cosine embedding loss of (x1, x2, target), where the target is 1 for similar pairs and
     * -1 otherwise.
     * @param margin the margin.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static MultiLoss cosineEmbedding(double margin, Reduction reduction) {
        return inputs -> {
            require(inputs, 3);
            return Functional.cosineEmbeddingLoss(inputs[0], inputs[1], inputs[2], margin, reduction);
        };
    }

    /**
     * Margin ranking loss of (score1, score2, target).
     * @param margin the margin.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static MultiLoss marginRanking(double margin, Reduction reduction) {
        return inputs -> {
            require(inputs, 3);
            return Functional.marginRankingLoss(inputs[0], inputs[1], inputs[2], margin, reduction);
        };
    }

    /**
     * Triplet margin loss of (anchor, positive, negative).
     * @param margin the margin.
     * @param p the order of the distance.
     * @param reduction how to reduce the losses.
     * @return the loss.
     */
    static MultiLoss tripletMargin(double margin, double p, Reduction reduction) {
        return inputs -> {
            require(inputs, 3);
            return Functional.tripletMarginLoss(inputs[0], inputs[1], inputs[2], margin, p, reduction);
        };
    }

    /**
     * Connectionist temporal classification loss of (log probabilities [time, batch, class],
     * targets, input lengths, target lengths).
     * @param blank the class of the blank label.
     * @param reduction how to reduce the losses.
     * @param zeroInfinity whether to turn infinite losses to zero.
     * @return the loss.
     */
    static MultiLoss ctc(int blank, Reduction reduction, boolean zeroInfinity) {
        return inputs -> {
            require(inputs, 4);
            return Functional.ctcLoss(inputs[0], inputs[1], lengths(inputs[2]), lengths(inputs[3]),
                    blank, reduction, zeroInfinity);
        };
    }

    /**
     * Margin Ranking Loss Function.
     * @param input1 the first input.
     * @param input2 the second input.
     * @param target the target/truth.
     * @return the loss.
     */
    static Tensor marginRanking(Tensor input1, Tensor input2, Tensor target) {
        return Functional.marginRankingLoss(input1, input2, target, 0.0, Reduction.MEAN);
    }

    /**
     * Triplet Margin Ranking Loss Function.
     * @param anchor the first input.
     * @param positive the second input.
     * @param negative the third input.
     * @return the loss.
     */
    static Tensor tripleMarginRanking(Tensor anchor, Tensor positive, Tensor negative) {
        return Functional.tripletMarginLoss(anchor, positive, negative, 1.0, 2.0, Reduction.MEAN);
    }

    private static void require(Tensor[] inputs, int n) {
        if (inputs.length != n) {
            throw new IllegalArgumentException("Expected " + n + " tensors, got " + inputs.length);
        }
    }

    private static long[] lengths(Tensor t) {
        try (Tensor cpu = t.to(Device.CPU()); Tensor longs = cpu.to(ScalarType.Int64);
             Tensor dense = longs.contiguous()) {
            return dense.longArray();
        }
    }
}
