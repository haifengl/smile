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
package smile.deep.train;

import smile.deep.Optimizer;
import smile.deep.layer.Layer;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.tensor.Device;

/**
 * What training steps and callbacks see of a running trainer.
 *
 * @author Haifeng Li
 */
public interface TrainContext {
    /**
     * Returns the model being trained.
     * @return the model.
     */
    Layer model();

    /**
     * Returns the optimizer.
     * @return the optimizer.
     */
    Optimizer optimizer();

    /**
     * Returns the learning rate scheduler.
     * @return the scheduler, or null.
     */
    LRScheduler scheduler();

    /**
     * Returns the number of optimizer steps taken.
     * @return the step count.
     */
    long step();

    /**
     * Returns the current epoch, starting at 0.
     * @return the epoch.
     */
    int epoch();

    /**
     * Returns the device of the model, to which the batches are moved.
     * @return the device.
     */
    Device device();

    /**
     * Returns whether a larger value of an evaluation result is better.
     *
     * @param name "loss" or the name of a metric given to the trainer.
     * @return false for the loss, {@code Metric.higherIsBetter()} for a metric.
     * @throws IllegalArgumentException if there is no such result.
     */
    boolean higherIsBetter(String name);
}
