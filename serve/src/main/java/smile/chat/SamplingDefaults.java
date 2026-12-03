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
package smile.chat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import smile.util.HuggingFaceHub;

/**
 * Sampling parameters applied to a chat request that does not set them. Hosted APIs are moving
 * away from client-side {@code temperature} / {@code top_p}; open-weight servers (vLLM, SGLang)
 * take the defaults from the checkpoint's {@code generation_config.json} instead, and so does this
 * server. Precedence, highest first:
 * <ol>
 *   <li>the request's own {@code temperature} / {@code top_p} (applied by the caller);</li>
 *   <li>{@code smile.chat.temperature} / {@code smile.chat.top-p};</li>
 *   <li>{@code temperature} / {@code top_p} in the checkpoint's {@code generation_config.json};</li>
 *   <li>{@code 1.0} / {@code 1.0} (no truncation), the SGLang fallback.</li>
 * </ol>
 * A value that is out of range is ignored with a warning and the next source is used.
 * ({@code do_sample} and {@code top_k} in {@code generation_config.json} are not used.)
 *
 * @param temperature the default temperature, {@code >= 0} ({@code 0} is greedy).
 * @param topP        the default nucleus threshold, in {@code (0, 1]}.
 * @param source      where the values came from, for the log.
 * @author Haifeng Li
 */
public record SamplingDefaults(double temperature, double topP, String source) {
    private static final Logger logger = Logger.getLogger(SamplingDefaults.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Used when nothing else is configured: temperature 1.0, no nucleus truncation. */
    public static final SamplingDefaults FALLBACK = new SamplingDefaults(1.0, 1.0, "built-in fallback");

    /**
     * Resolves the defaults for a checkpoint.
     *
     * @param checkpointDir the checkpoint directory, or {@code null} if it is not available locally.
     * @param temperature   the configured temperature ({@code smile.chat.temperature}).
     * @param topP          the configured top-p ({@code smile.chat.top-p}).
     * @return the defaults.
     */
    public static SamplingDefaults resolve(Path checkpointDir, Optional<Double> temperature, Optional<Double> topP) {
        JsonNode file = checkpointDir == null ? null : readGenerationConfig(checkpointDir);

        double t = FALLBACK.temperature;
        String tSource = "fallback";
        Double fileT = file == null ? null : number(file, "temperature", "generation_config.json");
        if (fileT != null && validTemperature(fileT)) {
            t = fileT;
            tSource = "generation_config.json";
        } else if (fileT != null) {
            logger.warnf("Ignoring temperature=%s in generation_config.json (must be >= 0)", fileT);
        }
        if (temperature.isPresent()) {
            if (validTemperature(temperature.get())) {
                t = temperature.get();
                tSource = "smile.chat.temperature";
            } else {
                logger.warnf("Ignoring smile.chat.temperature=%s (must be >= 0)", temperature.get());
            }
        }

        double p = FALLBACK.topP;
        String pSource = "fallback";
        Double fileP = file == null ? null : number(file, "top_p", "generation_config.json");
        if (fileP != null && validTopP(fileP)) {
            p = fileP;
            pSource = "generation_config.json";
        } else if (fileP != null) {
            logger.warnf("Ignoring top_p=%s in generation_config.json (must be in (0, 1])", fileP);
        }
        if (topP.isPresent()) {
            if (validTopP(topP.get())) {
                p = topP.get();
                pSource = "smile.chat.top-p";
            } else {
                logger.warnf("Ignoring smile.chat.top-p=%s (must be in (0, 1])", topP.get());
            }
        }
        return new SamplingDefaults(t, p, "temperature from " + tSource + ", top_p from " + pSource);
    }

    /**
     * Finds the local checkpoint directory of a model spec: the directory itself, or the Hugging Face
     * cache snapshot of a repository id.
     *
     * @param modelSpec a local directory or a Hugging Face repository id.
     * @return the directory, if it exists locally.
     */
    public static Optional<Path> checkpointDir(String modelSpec) {
        if (modelSpec == null || modelSpec.isBlank()) return Optional.empty();
        Path dir = Path.of(modelSpec);
        if (Files.isDirectory(dir)) return Optional.of(dir);
        try {
            return HuggingFaceHub.tryLoadFromCache(modelSpec, "config.json").map(Path::getParent);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private static boolean validTemperature(double t) {
        return Double.isFinite(t) && t >= 0.0;
    }

    private static boolean validTopP(double p) {
        return Double.isFinite(p) && p > 0.0 && p <= 1.0;
    }

    private static JsonNode readGenerationConfig(Path dir) {
        Path file = dir.resolve("generation_config.json");
        if (!Files.isRegularFile(file)) return null;
        try {
            return MAPPER.readTree(file.toFile());
        } catch (IOException | RuntimeException e) {
            logger.warnf("Cannot read %s: %s", file, e.getMessage());
            return null;
        }
    }

    private static Double number(JsonNode json, String field, String where) {
        JsonNode node = json.get(field);
        if (node == null || node.isNull()) return null;
        if (!node.isNumber()) {
            logger.warnf("Ignoring non-numeric %s in %s", field, where);
            return null;
        }
        return node.doubleValue();
    }
}
