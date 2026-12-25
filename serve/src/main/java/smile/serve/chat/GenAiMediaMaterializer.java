/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.serve.chat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import smile.llm.AudioUrlPart;
import smile.llm.ContentPart;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.TextPart;
import smile.llm.VideoUrlPart;

/**
 * Materializes data-URL / remote media to temp files for GenAI
 * {@code Images}/{@code Audios} loaders (local paths only).
 *
 * @author Haifeng Li
 */
public final class GenAiMediaMaterializer {
    private GenAiMediaMaterializer() {}

    /**
     * Rewrites image/audio parts to local file paths when needed.
     *
     * @param messages chat messages (may contain data URLs).
     * @return messages safe for {@link smile.onnx.genai.GenAiChatModel} multimodal.
     * @throws IOException if materialization fails.
     */
    public static Message[] materialize(Message[] messages) throws IOException {
        if (messages == null) {
            return null;
        }
        Message[] out = new Message[messages.length];
        Path dir = Files.createTempDirectory("smile-genai-media-");
        dir.toFile().deleteOnExit();
        for (int i = 0; i < messages.length; i++) {
            Message m = messages[i];
            if (m == null || !m.hasMedia()) {
                out[i] = m;
                continue;
            }
            List<ContentPart> parts = new ArrayList<>();
            for (ContentPart part : m.parts()) {
                parts.add(materializePart(part, dir));
            }
            out[i] = new Message(m.role(), parts, m.toolCalls(), m.toolCallId(), m.name());
        }
        return out;
    }

    private static ContentPart materializePart(ContentPart part, Path dir) throws IOException {
        return switch (part) {
            case ImageUrlPart image -> new ImageUrlPart(toLocalFile(image.url(), dir, "img"));
            case AudioUrlPart audio -> new AudioUrlPart(toLocalFile(audio.url(), dir, "aud"));
            case VideoUrlPart video -> throw new IOException(
                    "GenAI does not support video content parts");
            case TextPart text -> text;
            default -> part;
        };
    }

    /**
     * Checks the media URLs of a dialog against the media policy: inline
     * {@code data:} URLs always, remote and local ones only if enabled.
     *
     * @param messages the dialog.
     * @throws IOException if a URL is not allowed.
     */
    static void checkUrls(Message[] messages) throws IOException {
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            for (var part : message.parts()) {
                switch (part) {
                    case ImageUrlPart image -> checkUrl(image.url());
                    case VideoUrlPart video -> checkUrl(video.url());
                    case AudioUrlPart audio -> checkUrl(audio.url());
                    default -> { }
                }
            }
        }
    }

    private static void checkUrl(String url) throws IOException {
        if (url.startsWith("data:")) {
            return;
        }
        boolean remote = url.startsWith("http://") || url.startsWith("https://");
        String name = remote ? "smile.serve.allow-remote-media" : "smile.serve.allow-local-media";
        String env = remote ? "SMILE_SERVE_ALLOW_REMOTE_MEDIA" : "SMILE_SERVE_ALLOW_LOCAL_MEDIA";
        if (!Boolean.getBoolean(name) && !"true".equalsIgnoreCase(System.getenv(env))) {
            throw new IOException((remote ? "Remote media URLs" : "Local media paths")
                    + " are disabled by default; send inline data:<mime>;base64,... URIs instead");
        }
    }

    private static String toLocalFile(String url, Path dir, String prefix) throws IOException {
        if (url == null || url.isBlank()) {
            throw new IOException("Empty media URL");
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("data:")) {
            int comma = trimmed.indexOf(',');
            if (comma < 0) {
                throw new IOException("Invalid data URL");
            }
            String meta = trimmed.substring(5, comma);
            String payload = trimmed.substring(comma + 1);
            byte[] bytes = meta.toLowerCase(Locale.ROOT).contains(";base64")
                    ? Base64.getDecoder().decode(payload)
                    : payload.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String ext = extensionFromMime(meta);
            Path file = Files.createTempFile(dir, prefix, ext);
            Files.write(file, bytes);
            file.toFile().deleteOnExit();
            return file.toAbsolutePath().toString();
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            // http(s): disabled by default to prevent SSRF on stateless inference pods
            boolean allowRemote = Boolean.getBoolean("smile.serve.allow-remote-media")
                    || "true".equalsIgnoreCase(System.getenv("SMILE_SERVE_ALLOW_REMOTE_MEDIA"));
            if (!allowRemote) {
                throw new IOException(
                        "Remote media URLs are disabled by default; send inline data:<mime>;base64,... URIs instead");
            }
            try (var in = java.net.URI.create(trimmed).toURL().openStream()) {
                Path file = Files.createTempFile(dir, prefix, ".bin");
                Files.copy(in, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                file.toFile().deleteOnExit();
                return file.toAbsolutePath().toString();
            }
        }
        // Local file paths and file:// URIs are disabled by default to prevent arbitrary local file reads
        boolean allowLocal = Boolean.getBoolean("smile.serve.allow-local-media")
                || "true".equalsIgnoreCase(System.getenv("SMILE_SERVE_ALLOW_LOCAL_MEDIA"));
        if (!allowLocal) {
            throw new IOException(
                    "Local media paths are disabled by default; send inline data:<mime>;base64,... URIs instead");
        }
        if (trimmed.startsWith("file:")) {
            return Path.of(java.net.URI.create(trimmed)).toString();
        }
        return trimmed;
    }

    private static String extensionFromMime(String meta) {
        String m = meta.toLowerCase(Locale.ROOT);
        if (m.contains("png")) {
            return ".png";
        }
        if (m.contains("jpeg") || m.contains("jpg")) {
            return ".jpg";
        }
        if (m.contains("webp")) {
            return ".webp";
        }
        if (m.contains("wav")) {
            return ".wav";
        }
        if (m.contains("mpeg") || m.contains("mp3")) {
            return ".mp3";
        }
        return ".bin";
    }
}
