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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import smile.deep.data.Batch;
import smile.deep.tensor.Tensor;

/**
 * Several metrics of the same data as one. {@link #results()} has the values of all of them;
 * {@link #compute()} is that of the first.
 *
 * @author Haifeng Li
 */
public class MetricCollection implements Metric {
    private final List<Metric> metrics;

    /**
     * Constructor.
     * @param metrics the metrics, with different names.
     */
    public MetricCollection(Metric... metrics) {
        this.metrics = List.of(metrics);
        if (this.metrics.isEmpty()) {
            throw new IllegalArgumentException("No metric");
        }
        if (this.metrics.stream().map(Metric::name).distinct().count() != metrics.length) {
            throw new IllegalArgumentException("Metrics with the same name");
        }
    }

    /**
     * Returns the metrics.
     * @return the metrics.
     */
    public List<Metric> metrics() {
        return metrics;
    }

    @Override
    public String name() {
        return "MetricCollection";
    }

    @Override
    public void update(Tensor output, Tensor target) {
        metrics.forEach(m -> m.update(output, target));
    }

    @Override
    public void update(Batch batch, Tensor output) {
        metrics.forEach(m -> m.update(batch, output));
    }

    @Override
    public double compute() {
        return metrics.getFirst().compute();
    }

    @Override
    public Map<String, Double> results() {
        Map<String, Double> results = new LinkedHashMap<>();
        metrics.forEach(m -> results.putAll(m.results()));
        return results;
    }

    @Override
    public boolean higherIsBetter() {
        return metrics.getFirst().higherIsBetter();
    }

    @Override
    public Metric merge(Metric other) {
        MetricCollection o = Metrics.same(this, other);
        if (o.metrics.size() != metrics.size()) {
            throw new IllegalArgumentException("Different metrics");
        }
        for (int i = 0; i < metrics.size(); i++) metrics.get(i).merge(o.metrics.get(i));
        return this;
    }

    @Override
    public void reset() {
        metrics.forEach(Metric::reset);
    }

    @Override
    public String toString() {
        return metrics.toString();
    }
}
