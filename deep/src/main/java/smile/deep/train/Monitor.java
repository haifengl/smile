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

/** The best value so far of an evaluation result. */
final class Monitor {
    private final String name;
    private final double minDelta;
    private double best = Double.NaN;

    Monitor(String name, double minDelta) {
        if (!(minDelta >= 0)) throw new IllegalArgumentException("minDelta must not be negative: " + minDelta);
        this.name = java.util.Objects.requireNonNull(name);
        this.minDelta = minDelta;
    }

    /** Records a result and returns whether it is better than the best so far. NaN never is. */
    boolean improves(TrainContext context, Map<String, Double> results) {
        Double value = results.get(name);
        if (value == null) {
            throw new IllegalStateException("No evaluation result named " + name + " in " + results.keySet());
        }
        double gain = context.higherIsBetter(name) ? value - best : best - value;
        if (!Double.isNaN(value) && (Double.isNaN(best) || gain > minDelta)) {
            best = value;
            return true;
        }
        return false;
    }

    double best() {
        return best;
    }

    void restore(double value) {
        best = value;
    }
}
