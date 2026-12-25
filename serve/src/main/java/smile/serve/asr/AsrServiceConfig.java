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
package smile.serve.asr;

import java.util.Optional;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;

/**
 * Configuration of speech-to-text, {@code smile.asr.*}.
 *
 * @author Haifeng Li
 */
@ConfigMapping(prefix = "smile.asr")
public interface AsrServiceConfig {
    /**
     * A local Whisper checkpoint directory in the Hugging Face layout, or a
     * Hugging Face repository id. Without one, transcription is unavailable.
     */
    Optional<String> model();

    /** The model name that requests use; by default the directory name or repository id. */
    Optional<String> servedModelName();

    /** The CUDA device. */
    @WithDefault("0")
    int device();

    /** {@code float16} or {@code float32}. Without CUDA, float32 is used. */
    @WithDefault("float16")
    String dtype();

    /** The largest audio file in bytes. {@code quarkus.http.limits.max-body-size} must be larger. */
    @WithDefault("26214400")
    long maxUploadBytes();

    /** The longest recording in seconds. */
    @WithDefault("1800")
    int maxDurationSeconds();

    /** The most requests that wait or run; more get 429. */
    @WithDefault("32")
    int maxPending();

    /**
     * The most 30 second chunks decoded together, of waiting requests or of one
     * long recording. A recording with more chunks is transcribed on its own. Streaming requests are decoded alone.
     */
    @WithDefault("8")
    int maxBatchSize();
}
