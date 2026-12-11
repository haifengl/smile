/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.serve.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * OpenAI-compatible model object returned by {@code GET /v1/models} and
 * {@code GET /v1/models/{id}}, extended with a typed {@link ModelKind}
 * discriminator, optional {@code family} label, optional version summary
 * fields, and optional type-specific detail blocks on retrieve.
 *
 * @param id           model identifier (slug for SMILE/ONNX, served name for LLM).
 * @param created      Unix epoch seconds when the model became available.
 * @param object       always {@code "model"}.
 * @param ownedBy      organization / hub owner.
 * @param shutdownDate optional retirement date; always {@code null} for smile-serve.
 * @param kind         canonical model kind ({@link ModelKind}).
 * @param family       optional model family / algorithm label (e.g. {@code "random-forest"},
 *                     {@code "kmeans"} for SMILE; {@code "meta/llama3"}, {@code "alibaba/qwen3.5"}
 *                     for LLM; custom metadata {@code family}/{@code architecture}/{@code algorithm}
 *                     for ONNX; omitted when {@code null}).
 * @param version      active/resolved model version string (omitted for LLMs without versions).
 * @param versions     all loaded versions for this slug in ascending version order (omitted when null).
 * @param smile        SMILE {@code .sml} details (retrieve only).
 * @param onnx         ONNX graph details (retrieve only).
 * @param llm          chat LLM architecture details (retrieve only).
 *
 * @author Haifeng Li
 * @see <a href="https://developers.openai.com/api/reference/resources/models/methods/list">OpenAI List models</a>
 * @see <a href="https://developers.openai.com/api/reference/resources/models/methods/retrieve">OpenAI Retrieve model</a>
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ModelObject(
        String id,
        long created,
        @JsonProperty("object") String object,
        String ownedBy,
        String shutdownDate,
        ModelKind kind,
        @JsonInclude(JsonInclude.Include.NON_NULL) String family,
        @JsonInclude(JsonInclude.Include.NON_NULL) String version,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<String> versions,
        @JsonInclude(JsonInclude.Include.NON_NULL) SmileModelDetails smile,
        @JsonInclude(JsonInclude.Include.NON_NULL) OnnxModelDetails onnx,
        @JsonInclude(JsonInclude.Include.NON_NULL) LlmModelDetails llm) {

    /** Fallback {@code owned_by} when no owner metadata is available. */
    public static final String UNKNOWN_OWNER = "Unknown";

    /**
     * Builds a lean list/catalog model object (no family, version metadata, or detail blocks).
     */
    public static ModelObject of(String id, long created, String ownedBy, ModelKind kind) {
        return of(id, created, ownedBy, kind, null, null, null, null, null, null);
    }

    /**
     * Builds a lean versioned list/catalog model object (no retrieve-only detail blocks).
     */
    public static ModelObject of(String id, long created, String ownedBy, ModelKind kind,
                                 String family, String version, List<String> versions) {
        return of(id, created, ownedBy, kind, family, version, versions, null, null, null);
    }

    /**
     * Builds a model object without version fields, optionally with family and retrieve-only detail blocks.
     */
    public static ModelObject of(String id, long created, String ownedBy, ModelKind kind,
                                 String family,
                                 SmileModelDetails smile, OnnxModelDetails onnx, LlmModelDetails llm) {
        return of(id, created, ownedBy, kind, family, null, null, smile, onnx, llm);
    }

    /**
     * Builds a model object without family/version fields, optionally with retrieve-only detail blocks.
     */
    public static ModelObject of(String id, long created, String ownedBy, ModelKind kind,
                                 SmileModelDetails smile, OnnxModelDetails onnx, LlmModelDetails llm) {
        return of(id, created, ownedBy, kind, null, null, null, smile, onnx, llm);
    }

    /**
     * Builds a model object with optional family, version metadata, and retrieve-only detail blocks.
     */
    public static ModelObject of(String id, long created, String ownedBy, ModelKind kind,
                                 String family, String version, List<String> versions,
                                 SmileModelDetails smile, OnnxModelDetails onnx, LlmModelDetails llm) {
        Objects.requireNonNull(kind, "kind");
        String owner = (ownedBy == null || ownedBy.isBlank()) ? UNKNOWN_OWNER : ownedBy;
        String fam = (family == null || family.isBlank()) ? null : family.trim();
        return new ModelObject(id, created, "model", owner, null, kind, fam, version, versions, smile, onnx, llm);
    }

    /**
     * Derives {@code owned_by} from a Hugging Face repo id ({@code owner/name}).
     *
     * @param repoId the Hugging Face repository id.
     * @return the owner segment, or the whole id when no slash is present.
     */
    public static String ownedByFromHuggingFaceId(String repoId) {
        if (repoId == null || repoId.isBlank()) {
            return UNKNOWN_OWNER;
        }
        String id = repoId.trim();
        int slash = id.indexOf('/');
        return slash > 0 ? id.substring(0, slash) : id;
    }

    /**
     * Derives {@code owned_by} from a model family label (first path segment).
     *
     * @param family the model family label.
     * @return the first segment of the family string.
     */
    public static String ownedByFromFamily(String family) {
        if (family == null || family.isBlank()) {
            return UNKNOWN_OWNER;
        }
        String f = family.trim();
        int slash = f.indexOf('/');
        return slash > 0 ? f.substring(0, slash) : f;
    }

    /**
     * Resolves {@code owned_by} from SMILE model tags: prefers {@code author},
     * then {@code owner} (case-insensitive). Returns {@link #UNKNOWN_OWNER}
     * when neither is present.
     *
     * @param tags model tags, or {@code null}.
     * @return the owner string.
     */
    public static String ownedByFromTags(Properties tags) {
        if (tags == null || tags.isEmpty()) {
            return UNKNOWN_OWNER;
        }
        String value = firstTag(tags, "author", "owner");
        return (value == null || value.isBlank()) ? UNKNOWN_OWNER : value.trim();
    }

    /**
     * Resolves {@code owned_by} from a string map (e.g. ONNX custom metadata),
     * preferring {@code author} then {@code owner}.
     *
     * @param metadata key/value metadata, or {@code null}.
     * @return the owner string.
     */
    public static String ownedByFromMap(Map<String, String> metadata) {
        return firstMapValue(metadata, "author", "owner").orElse(UNKNOWN_OWNER);
    }

    /**
     * Resolves {@code family} from a string map (e.g. ONNX custom metadata),
     * preferring {@code family}, then {@code architecture}, then {@code algorithm}
     * (case-insensitive).
     *
     * @param metadata key/value metadata, or {@code null}.
     * @return the trimmed family label, or empty when absent/blank.
     */
    public static Optional<String> familyFromMap(Map<String, String> metadata) {
        return firstMapValue(metadata, "family", "architecture", "algorithm");
    }

    /**
     * Returns the file's last-modified time as Unix seconds, or "now" on error.
     *
     * @param path the model file path.
     * @return Unix epoch seconds.
     */
    public static long createdFromPath(Path path) {
        try {
            FileTime time = Files.getLastModifiedTime(path);
            return time.toInstant().getEpochSecond();
        } catch (IOException | NullPointerException e) {
            return java.time.Instant.now().getEpochSecond();
        }
    }

    private static Optional<String> firstMapValue(Map<String, String> metadata, String... keys) {
        if (metadata == null || metadata.isEmpty()) {
            return Optional.empty();
        }
        for (String key : keys) {
            for (var entry : metadata.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key)
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    return Optional.of(entry.getValue().trim());
                }
            }
        }
        return Optional.empty();
    }

    private static String firstTag(Properties tags, String... keys) {
        for (String key : keys) {
            for (String name : tags.stringPropertyNames()) {
                if (name.equalsIgnoreCase(key)) {
                    return tags.getProperty(name);
                }
            }
        }
        return null;
    }
}
