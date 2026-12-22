/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.optim.lr;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.Optimizer;

/** A scheduler made of other schedulers of the same optimizer. */
abstract class Composite extends LRScheduler {
    final List<LRScheduler> schedulers;

    Composite(Optimizer optimizer, List<? extends LRScheduler> schedulers) {
        super(optimizer, schedulers.getFirst().unit());
        for (LRScheduler scheduler : schedulers) {
            if (scheduler.optimizer != optimizer) {
                throw new IllegalArgumentException("The schedulers must schedule the same optimizer");
            }
            if (scheduler instanceof ReduceLROnPlateau) {
                throw new IllegalArgumentException("ReduceLROnPlateau cannot be combined");
            }
        }
        this.schedulers = List.copyOf(schedulers);
    }

    @Override
    protected double[] rates(long epoch, boolean initial) {
        return current();
    }

    @Override
    protected void save(Map<String, String> state) {
        for (int i = 0; i < schedulers.size(); i++) {
            String prefix = i + ".";
            schedulers.get(i).state().forEach((key, value) -> state.put(prefix + key, value));
        }
    }

    @Override
    protected void load(Map<String, String> state) {
        for (int i = 0; i < schedulers.size(); i++) {
            String prefix = i + ".";
            Map<String, String> nested = new LinkedHashMap<>();
            state.forEach((key, value) -> {
                if (key.startsWith(prefix)) nested.put(key.substring(prefix.length()), value);
            });
            schedulers.get(i).loadState(nested);
        }
    }
}
