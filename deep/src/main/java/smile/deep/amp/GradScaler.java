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
package smile.deep.amp;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.Optimizer;
import smile.deep.optim.ParamGroup;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.AtenOps;
import smile.util.AutoScope;

/**
 * Scales the loss so that FP16 gradients don't underflow, and skips the optimizer step when
 * a gradient overflows, as {@code torch.amp.GradScaler} does:
 *
 * <pre>{@code
 * scaler.scale(loss).backward();
 * scaler.unscale(optimizer);      // only needed to clip gradients before the step
 * scaler.step(optimizer);
 * scaler.update();
 * optimizer.zeroGrad();
 * }</pre>
 *
 * <p>The scale shrinks when a step is skipped and grows after a number of steps without
 * overflow. {@link #step} reads one flag from the device.
 *
 * @author Haifeng Li
 */
public final class GradScaler {
    private final double growthFactor;
    private final double backoffFactor;
    private final int growthInterval;
    private final Map<Optimizer, Tensor> foundInf = new IdentityHashMap<>();
    private final Map<Optimizer, Boolean> overflows = new IdentityHashMap<>();
    private float scale;
    private int growthTracker;

    /**
     * A scaler with the defaults of PyTorch.
     */
    public GradScaler() {
        this(65536, 2, 0.5, 2000);
    }

    /**
     * Constructor.
     * @param initScale the first scale.
     * @param growthFactor multiplies the scale after {@code growthInterval} steps without overflow.
     * @param backoffFactor multiplies the scale after an overflow.
     * @param growthInterval the number of steps between growths.
     */
    public GradScaler(double initScale, double growthFactor, double backoffFactor, int growthInterval) {
        if (!(initScale > 0) || !(growthFactor > 1) || !(backoffFactor > 0 && backoffFactor < 1) || growthInterval <= 0) {
            throw new IllegalArgumentException("Needs initScale > 0, growthFactor > 1, 0 < backoffFactor < 1 and growthInterval > 0");
        }
        this.scale = (float) initScale;
        this.growthFactor = growthFactor;
        this.backoffFactor = backoffFactor;
        this.growthInterval = growthInterval;
    }

    /**
     * Returns the current scale.
     * @return the scale.
     */
    public float scale() {
        return scale;
    }

    /**
     * Returns the loss multiplied by the scale.
     * @param loss the loss.
     * @return the scaled loss, to run the backward pass on.
     */
    public Tensor scale(Tensor loss) {
        return loss.mul(scale);
    }

    /**
     * Divides the gradients of an optimizer by the scale, and notes whether one isn't finite.
     * @param optimizer the optimizer.
     */
    public void unscale(Optimizer optimizer) {
        if (foundInf.containsKey(optimizer) || overflows.containsKey(optimizer)) {
            throw new IllegalStateException("The gradients of this optimizer are already unscaled");
        }
        try (AutoScope scope = new AutoScope()) {
            Map<String, List<Tensor>> devices = new LinkedHashMap<>();
            for (ParamGroup group : optimizer.paramGroups()) {
                for (Tensor p : group.params()) {
                    Tensor grad = p.grad().map(scope::add).orElse(null);
                    if (grad == null) continue;
                    if (grad.dtype() == ScalarType.Half) {
                        throw new IllegalStateException("FP16 gradients can't be unscaled: keep the parameters in FP32");
                    }
                    var device = grad.device();
                    devices.computeIfAbsent(device.type() + ":" + device.index(), key -> new ArrayList<>()).add(grad);
                }
            }

            Tensor found = null;
            for (List<Tensor> grads : devices.values()) {
                var options = new Tensor.Options().device(grads.getFirst().device()).dtype(ScalarType.Float);
                Tensor flag = scope.add(Tensor.zeros(options, 1));
                Tensor inverse = scope.add(Tensor.zeros(options, 1)).fill_((double) (float) (1.0 / scale));
                Aten.call(AtenOps.AMP_UNSCALE_, grads.toArray(Tensor[]::new), flag, inverse);
                found = found == null ? flag : scope.add(found.add(scope.add(flag.to(found.device()))));
            }
            if (found == null) {
                overflows.put(optimizer, false);
            } else {
                found.detachFromScopes();
                scope.remove(found);
                foundInf.put(optimizer, found);
            }
        }
    }

    /**
     * Unscales the gradients if that isn't done yet, and steps the optimizer unless a
     * gradient isn't finite.
     * @param optimizer the optimizer.
     * @return true if the optimizer stepped.
     */
    public boolean step(Optimizer optimizer) {
        if (!foundInf.containsKey(optimizer) && !overflows.containsKey(optimizer)) {
            unscale(optimizer);
        }
        Tensor found = foundInf.remove(optimizer);
        boolean overflow = false;
        if (found != null) {
            try (found) {
                overflow = found.doubleValue() > 0;
            }
        }
        overflows.put(optimizer, overflow);
        if (!overflow) optimizer.step();
        return !overflow;
    }

    /**
     * Adjusts the scale after the optimizers have stepped.
     */
    public void update() {
        if (overflows.isEmpty() || !foundInf.isEmpty()) {
            throw new IllegalStateException("Call step before update");
        }
        if (overflows.containsValue(true)) {
            scale = (float) (scale * backoffFactor);
            growthTracker = 0;
        } else if (++growthTracker == growthInterval) {
            float grown = (float) (scale * growthFactor);
            if (Float.isFinite(grown)) scale = grown;
            growthTracker = 0;
        }
        overflows.clear();
    }

    /**
     * Returns the state to save in a checkpoint.
     * @return the state.
     */
    public Map<String, String> state() {
        return Map.of("scale", Float.toString(scale), "growth_tracker", Integer.toString(growthTracker));
    }

    /**
     * Restores a state from {@link #state}.
     * @param state the state.
     */
    public void loadState(Map<String, String> state) {
        scale = Float.parseFloat(state.get("scale"));
        growthTracker = Integer.parseInt(state.get("growth_tracker"));
    }
}
