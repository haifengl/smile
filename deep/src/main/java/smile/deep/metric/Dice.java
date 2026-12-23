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
package smile.deep.metric;

import java.util.Map;

/**
 * The Dice coefficient, 2|A∩B| / (|A| + |B|), of each class and their mean, as used for
 * segmentation. The inputs are those of {@link ConfusionMatrix}.
 *
 * @author Haifeng Li
 */
public class Dice extends ConfusionMatrix {
    /**
     * Constructor.
     * @param classes the number of classes, at least 2.
     */
    public Dice(int classes) {
        super(classes);
    }

    @Override
    public String name() {
        return "Dice";
    }

    @Override
    public Map<String, Double> results() {
        return perClass((tp, actual, predicted) -> 2.0 * tp / (actual + predicted));
    }

    @Override
    public double compute() {
        return results().get(name());
    }

    @Override
    public String toString() {
        return String.format("%s = %.2f", name(), 100 * compute());
    }
}
