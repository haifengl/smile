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

import java.lang.foreign.MemorySegment;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import smile.deep.tensor.Tensor;
import smile.torch.FunctionOps;
import smile.util.AutoScope;

/**
 * An operator with its own gradient, as {@code torch.autograd.Function}:
 *
 * <pre>{@code
 * class Exp extends AutogradFunction {
 *     protected Tensor[] forward(Context context, Tensor... inputs) {
 *         Tensor y = inputs[0].exp();
 *         context.saveForBackward(y);
 *         return new Tensor[] {y};
 *     }
 *
 *     protected Tensor[] backward(Context context, Tensor... grads) {
 *         return new Tensor[] {grads[0].mul(context.saved()[0])};
 *     }
 * }
 * Tensor y = new Exp().apply(x)[0];
 * }</pre>
 *
 * <p>{@code backward} runs on the thread that calls {@code Tensor.backward()} or, for CUDA,
 * on a thread of the autograd engine. It returns one gradient, or null, for every input.
 * Autograd records its operators only when a gradient of the gradient is asked for.
 *
 * <p>The tensors that the methods receive and create are released when the method returns,
 * except the ones returned or saved. Keep tensors for {@code backward} only with
 * {@link Context#saveForBackward}: a field or a {@link Context#setAttribute attribute}
 * holding an output of {@code forward} would keep the graph alive forever.
 *
 * @author Haifeng Li
 */
public abstract class AutogradFunction {
    /**
     * Constructor.
     */
    protected AutogradFunction() {
    }

    /**
     * The state of one application of a function, shared by its forward and backward.
     */
    public static final class Context {
        private final AutogradFunction function;
        private MemorySegment frame;
        private Tensor[] save = new Tensor[0];
        private Tensor[] nonDifferentiable = new Tensor[0];
        private Tensor[] saved;
        private Object attribute;
        private int inputs;

        private Context(AutogradFunction function) {
            this.function = function;
        }

        /**
         * In forward: keeps inputs or outputs for backward. Calling it again replaces them.
         * @param tensors the tensors.
         */
        public void saveForBackward(Tensor... tensors) {
            save = tensors.clone();
        }

        /**
         * In backward: returns the tensors of {@link #saveForBackward}.
         * @return the saved tensors.
         */
        public Tensor[] saved() {
            if (saved == null) saved = FunctionOps.saved(frame);
            return saved.clone();
        }

        /**
         * In forward: marks outputs that have no gradient, such as indices.
         * @param tensors the outputs.
         */
        public void markNonDifferentiable(Tensor... tensors) {
            nonDifferentiable = tensors.clone();
        }

        /**
         * Returns whether the gradient of an input is needed.
         * @param input the index of the input.
         * @return true if it is needed.
         */
        public boolean needsInputGrad(int input) {
            return FunctionOps.needsInputGrad(frame, input);
        }

        /**
         * Keeps a value that isn't a tensor, such as a shape, for backward.
         * @param value the value.
         */
        public void setAttribute(Object value) {
            attribute = value;
        }

        /**
         * Returns the value of {@link #setAttribute}.
         * @return the value.
         */
        public Object attribute() {
            return attribute;
        }
    }

    private static final ConcurrentHashMap<Long, Context> CALLS = new ConcurrentHashMap<>();
    private static final AtomicLong IDS = new AtomicLong();

    private static final FunctionOps.Callbacks CALLBACKS = new FunctionOps.Callbacks() {
        @Override
        public void forward(long id, Tensor[] inputs, MemorySegment frame) {
            Context context = CALLS.get(id);
            run(context, inputs, frame, () -> {
                Tensor[] outputs = context.function.forward(context, inputs);
                FunctionOps.outputs(frame, outputs);
                if (context.save.length > 0) FunctionOps.save(frame, context.save);
                if (context.nonDifferentiable.length > 0) {
                    FunctionOps.markNonDifferentiable(frame, context.nonDifferentiable);
                }
                context.save = new Tensor[0];
                context.nonDifferentiable = new Tensor[0];
            });
        }

        @Override
        public void backward(long id, Tensor[] grads, MemorySegment frame) {
            Context context = CALLS.get(id);
            run(context, grads, frame, () -> {
                Tensor[] result = context.function.backward(context, grads);
                // LibTorch doesn't check this for a C++ function.
                if (result.length != context.inputs) {
                    throw new IllegalStateException("backward returned " + result.length
                            + " gradients for " + context.inputs + " inputs");
                }
                FunctionOps.outputs(frame, result);
            });
        }

        @Override
        public void release(long id) {
            CALLS.remove(id);
        }
    };

    /** Runs a callback in a tensor scope of its own. */
    private static void run(Context context, Tensor[] arguments, MemorySegment frame, Runnable callback) {
        AutoScope scope = new AutoScope();
        for (Tensor t : arguments) {
            if (t != null) scope.add(t);
        }
        Tensor.push(scope);
        try {
            context.frame = frame;
            callback.run();
        } finally {
            context.frame = null;
            context.saved = null;
            Tensor.pop();
        }
    }

    /**
     * Computes the outputs.
     * @param context the state of this application.
     * @param inputs the inputs.
     * @return the outputs.
     */
    protected abstract Tensor[] forward(Context context, Tensor... inputs);

    /**
     * Computes the gradients of the inputs.
     * @param context the state of this application.
     * @param grads the gradients of the outputs.
     * @return one gradient, or null, for every input.
     */
    protected abstract Tensor[] backward(Context context, Tensor... grads);

    /**
     * Applies the function, recording it for autograd if an input requires a gradient.
     * @param inputs the inputs.
     * @return the outputs.
     */
    public final Tensor[] apply(Tensor... inputs) {
        long id = IDS.incrementAndGet();
        Context context = new Context(this);
        context.inputs = inputs.length;
        CALLS.put(id, context);
        try {
            return FunctionOps.apply(id, CALLBACKS, inputs);
        } catch (RuntimeException | Error e) {
            CALLS.remove(id);
            throw e;
        }
    }

    /** The number of applications whose graph is alive, for tests. */
    static int live() {
        return CALLS.size();
    }
}
