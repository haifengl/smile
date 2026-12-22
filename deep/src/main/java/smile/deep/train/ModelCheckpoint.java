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

import java.nio.file.Path;
import java.util.Map;

/**
 * Saves the weights of the model whenever an evaluation result is the best so
 * far. With EMA, these are the averaged weights. To save the complete training
 * state for resuming, set {@link Trainer.Builder#checkpointDir}.
 *
 * @author Haifeng Li
 */
public class ModelCheckpoint implements Callback {
    private final Path file;
    private final Monitor monitor;

    /**
     * Constructor.
     *
     * @param file the safetensors file to write.
     * @param monitor "loss" or the name of a metric.
     */
    public ModelCheckpoint(Path file, String monitor) {
        this.file = file;
        this.monitor = new Monitor(monitor, 0);
    }

    @Override
    public void onEvalEnd(TrainContext context, Map<String, Double> results) {
        if (monitor.improves(context, results)) {
            TrainingState.writeWeights(context.model(), file);
        }
    }

    @Override
    public Map<String, String> state() {
        return Map.of("best", Double.toString(monitor.best()));
    }

    @Override
    public void loadState(Map<String, String> state) {
        monitor.restore(Double.parseDouble(state.get("best")));
    }
}
