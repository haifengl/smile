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

import java.util.Map;

/**
 * Logs the loss, the learning rate and the evaluation results.
 *
 * @author Haifeng Li
 */
public class ProgressLogger implements Callback {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(ProgressLogger.class);

    /** Constructor. */
    public ProgressLogger() { }

    @Override
    public void onLog(TrainContext context, double loss) {
        logger.info(String.format("Epoch: %d | Step: %d | Loss: %.4f | LR: %.5f",
                context.epoch() + 1, context.step(), loss, context.optimizer().learningRates()[0]));
    }

    @Override
    public void onEvalEnd(TrainContext context, Map<String, Double> results) {
        var message = new StringBuilder(String.format("Epoch: %d | Step: %d", context.epoch() + 1, context.step()));
        results.forEach((name, value) -> message.append(String.format(" | %s: %.4f", name, value)));
        logger.info(message.toString());
    }
}
