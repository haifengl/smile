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
package smile.serve.embedding;

import java.util.Optional;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Configuration of the embeddings API, {@code smile.embedding.*}.
 *
 * @author Haifeng Li
 */
@ConfigMapping(prefix = "smile.embedding")
public interface EmbeddingServiceConfig {
    /**
     * A local embedding model checkpoint directory in the Hugging Face layout,
     * or a Hugging Face repository id. Without one, embeddings are unavailable.
     */
    Optional<String> model();

    /** The model name that requests use; by default the directory name or repository id. */
    Optional<String> servedModelName();

    /** The CUDA device. */
    @WithDefault("0")
    int device();

    /** {@code bfloat16} or {@code float32}. Without CUDA, float32 is used. */
    @WithDefault("bfloat16")
    String dtype();

    /** The most tokens of one input; longer ones get 400. The model may allow fewer. */
    @WithDefault("8192")
    int maxInputTokens();

    /**
     * The tokens of a forward pass: inputs times the longest of them. Also the
     * tokens that waiting requests add to one round of the model.
     */
    @WithDefault("16384")
    int maxBatchTokens();

    /** The most requests that wait or run; more get 429. */
    @WithDefault("64")
    int maxPending();
}
