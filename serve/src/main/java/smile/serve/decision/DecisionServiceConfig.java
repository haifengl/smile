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

import java.util.Optional;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Configuration of the decision API, {@code smile.decision.*}.
 *
 * @author Haifeng Li
 */
@ConfigMapping(prefix = "smile.decision")
public interface DecisionServiceConfig {
    /**
     * A local decision model checkpoint directory in the Hugging Face layout,
     * or a Hugging Face repository id. Without one, decisions are unavailable.
     */
    Optional<String> model();

    /** The model name that requests use; by default the directory name or repository id. */
    Optional<String> servedModelName();

    /** The CUDA device. */
    @WithDefault("0")
    int device();

    /**
     * The layout of a request that names none: {@code state_sees_own_question}
     * (one read per question) or {@code state_sees_no_questions} (one read per
     * request).
     */
    @WithDefault("state_sees_own_question")
    String attentionLayout();

    /** The most tokens of one read; longer ones get 400. */
    @WithDefault("32768")
    int maxInputTokens();

    /** The most tokens of all reads of one request; more get 400. */
    @WithDefault("1048576")
    int maxRequestTokens();

    /** The tokens of the reads that share a forward pass; one longer read runs alone. */
    @WithDefault("32768")
    int maxBatchTokens();

    /** The most requests that wait or run; more get 429. */
    @WithDefault("64")
    int maxPending();
}
