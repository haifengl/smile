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
 * Stops training when an evaluation result hasn't improved for a number of
 * evaluations.
 *
 * @author Haifeng Li
 */
public class EarlyStopping implements Callback {
    private final Monitor monitor;
    private final int patience;
    private int stale;

    /**
     * Constructor.
     *
     * @param monitor "loss" or the name of a metric.
     * @param patience the number of evaluations without improvement to stop after.
     * @param minDelta the smallest change that counts as an improvement.
     */
    public EarlyStopping(String monitor, int patience, double minDelta) {
        if (patience <= 0) throw new IllegalArgumentException("patience must be positive: " + patience);
        this.monitor = new Monitor(monitor, minDelta);
        this.patience = patience;
    }

    @Override
    public void onEvalEnd(TrainContext context, Map<String, Double> results) {
        stale = monitor.improves(context, results) ? 0 : stale + 1;
    }

    @Override
    public boolean requestStop() {
        return stale >= patience;
    }

    @Override
    public Map<String, String> state() {
        return Map.of("best", Double.toString(monitor.best()), "stale", Integer.toString(stale));
    }

    @Override
    public void loadState(Map<String, String> state) {
        monitor.restore(Double.parseDouble(state.get("best")));
        stale = Integer.parseInt(state.get("stale"));
    }
}
