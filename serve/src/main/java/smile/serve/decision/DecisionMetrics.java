/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.serve.decision;

import java.util.function.IntSupplier;

/**
 * A sink of the metrics of the decision API. Implementations are CDI beans,
 * found with {@code @All List<DecisionMetrics>}; there is none by default.
 * Methods are called from request threads and must be thread safe.
 *
 * @author Haifeng Li
 */
public interface DecisionMetrics {
    /**
     * Called once when a model starts to be served.
     *
     * @param modelId the public name of the model.
     * @param pending returns the number of requests that wait or run.
     */
    void bind(String modelId, IntSupplier pending);

    /**
     * Records a request that was answered.
     *
     * @param questions the number of questions.
     * @param reads the number of reads.
     * @param tokens the number of tokens of all reads.
     * @param nanos the time from admission to the result.
     */
    void recordRequest(int questions, int reads, int tokens, long nanos);

    /** Records a request refused because too many were pending. */
    void recordRejected();
}
