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

import java.util.Optional;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Configuration of the rerank API, {@code smile.rerank.*}.
 *
 * @author Haifeng Li
 */
@ConfigMapping(prefix = "smile.rerank")
public interface RerankServiceConfig {
    /**
     * A local reranker checkpoint directory in the Hugging Face layout, or a
     * Hugging Face repository id. Without one, reranking is unavailable.
     */
    Optional<String> model();

    /** The model name that requests use; by default the directory name or repository id. */
    Optional<String> servedModelName();

    /** The CUDA device. */
    @WithDefault("0")
    int device();

    /** The most tokens of the query and one document; a longer document is cut. */
    @WithDefault("8192")
    int maxInputTokens();

    /** The most tokens of all reads of one request; more get 400. */
    @WithDefault("1048576")
    long maxRequestTokens();

    /** The padded tokens of the reads that share a forward pass; one longer read runs alone. */
    @WithDefault("16384")
    int maxBatchTokens();

    /** The most requests that wait or run; more get 429. */
    @WithDefault("64")
    int maxPending();
}
