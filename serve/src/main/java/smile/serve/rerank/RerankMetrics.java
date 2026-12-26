/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.serve.rerank;

import java.util.function.IntSupplier;

/**
 * A sink of the metrics of the rerank API. Implementations are CDI beans, found
 * with {@code @All List<RerankMetrics>}; there is none by default. Methods are
 * called from request threads and must be thread safe.
 *
 * @author Haifeng Li
 */
public interface RerankMetrics {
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
     * @param documents the number of documents.
     * @param tokens the number of tokens of all reads.
     * @param nanos the time from admission to the result.
     */
    void recordRequest(int documents, long tokens, long nanos);

    /** Records a request refused because too many were pending. */
    void recordRejected();
}
