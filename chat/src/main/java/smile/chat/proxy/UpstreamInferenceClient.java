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
package smile.chat.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.ServiceUnavailableException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

/**
 * Lightweight Java 25 virtual-thread HTTP client forwarding inference API calls
 * ({@code /v1/chat/completions}, {@code /v1/models}, {@code /v1/smile/*},
 * {@code /v1/onnx/*}) to the configured upstream inference engine.
 *
 * @author Haifeng Li
 */
@ApplicationScoped
public class UpstreamInferenceClient {
    private static final Logger LOG = Logger.getLogger(UpstreamInferenceClient.class);

    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade", "host", "content-length"
    );

    private static final String[] FORWARDED_RESPONSE_HEADERS = {
            "X-Model-Id", "X-Model-Version"
    };

    private final UpstreamConfig config;
    private final ExecutorService executor;
    private final HttpClient httpClient;

    /**
     * Constructs the upstream inference client.
     *
     * @param config upstream endpoint and timeout configuration.
     */
    @Inject
    public UpstreamInferenceClient(UpstreamConfig config) {
        this.config = config;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        int connectSec = Math.max(1, config.connectTimeoutSeconds());
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(connectSec))
                .executor(executor)
                .build();
    }

    /** Returns the normalized upstream base URL without trailing slash. */
    public String baseUrl() {
        String raw = config.url();
        if (raw == null || raw.isBlank()) {
            return "http://127.0.0.1:8888";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Resolves a relative API path (with optional query string) against the upstream base URL.
     *
     * @param pathAndQuery path starting with {@code /}, optionally followed by {@code ?query}.
     * @return full upstream URI.
     */
    public URI resolve(String pathAndQuery) {
        String normalized = (pathAndQuery == null || pathAndQuery.isEmpty())
                ? "/"
                : (pathAndQuery.startsWith("/") ? pathAndQuery : "/" + pathAndQuery);
        return URI.create(baseUrl() + normalized);
    }

    /**
     * Sends a buffered HTTP request to the upstream inference engine.
     *
     * @param method       HTTP method.
     * @param pathAndQuery relative path and optional query string.
     * @param body         optional request payload bytes.
     * @param contentType  optional {@code Content-Type} header.
     * @param accept       optional {@code Accept} header.
     * @param extraHeaders additional headers (authorization, routing, session affinity).
     * @return upstream HTTP response carrying byte array body.
     */
    public HttpResponse<byte[]> forward(
            String method,
            String pathAndQuery,
            byte[] body,
            String contentType,
            String accept,
            Map<String, String> extraHeaders
    ) {
        HttpRequest req = buildRequest(method, pathAndQuery, body, contentType, accept, extraHeaders, true);
        try {
            return httpClient.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceUnavailableException("Interrupted while contacting upstream inference engine");
        } catch (IOException e) {
            LOG.warnf(e, "Upstream inference call failed: %s %s", method, req.uri());
            throw new ServiceUnavailableException(
                    "Upstream inference engine unavailable: " + e.getMessage());
        }
    }

    /**
     * Sends a streaming HTTP request to the upstream inference engine.
     * The caller is responsible for closing {@code response.body()}.
     *
     * @param method       HTTP method.
     * @param pathAndQuery relative path and optional query string.
     * @param body         optional request payload bytes.
     * @param contentType  optional {@code Content-Type} header.
     * @param accept       optional {@code Accept} header.
     * @param extraHeaders additional headers.
     * @return upstream HTTP response carrying a streaming {@link InputStream}.
     */
    public HttpResponse<InputStream> forwardStream(
            String method,
            String pathAndQuery,
            byte[] body,
            String contentType,
            String accept,
            Map<String, String> extraHeaders
    ) {
        HttpRequest req = buildRequest(method, pathAndQuery, body, contentType, accept, extraHeaders, false);
        try {
            return httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServiceUnavailableException("Interrupted while streaming from upstream inference engine");
        } catch (IOException e) {
            LOG.warnf(e, "Upstream streaming call failed: %s %s", method, req.uri());
            throw new ServiceUnavailableException(
                    "Upstream inference engine unavailable: " + e.getMessage());
        }
    }

    /**
     * Sends a streaming HTTP request asynchronously so callers can cancel the
     * upstream request even before response headers arrive.
     *
     * @param method       HTTP method.
     * @param pathAndQuery relative path and optional query string.
     * @param body         optional request payload bytes.
     * @param contentType  optional {@code Content-Type} header.
     * @param accept       optional {@code Accept} header.
     * @param extraHeaders additional headers.
     * @return future completing with the upstream streaming response.
     */
    public CompletableFuture<HttpResponse<InputStream>> forwardStreamAsync(
            String method,
            String pathAndQuery,
            byte[] body,
            String contentType,
            String accept,
            Map<String, String> extraHeaders
    ) {
        HttpRequest req = buildRequest(method, pathAndQuery, body, contentType, accept, extraHeaders, false);
        return httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
    }

    /**
     * Probes the upstream inference engine via {@code GET /v1/models} within the
     * given timeout. Any HTTP status below 500 indicates the upstream is reachable.
     *
     * @param timeout probe timeout.
     * @return {@code true} if upstream responds with status {@code < 500}.
     */
    public boolean isReachable(Duration timeout) {
        try {
            HttpRequest req = HttpRequest.newBuilder(resolve("/v1/models"))
                    .timeout(timeout)
                    .GET()
                    .build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            return resp.statusCode() < 500;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Copies SMILE model routing response headers ({@code X-Model-Id},
     * {@code X-Model-Version}) from an upstream response onto a JAX-RS builder.
     */
    public static void copyMetadataHeaders(java.net.http.HttpHeaders upstreamHeaders,
                                           Response.ResponseBuilder builder) {
        if (upstreamHeaders == null || builder == null) {
            return;
        }
        for (String name : FORWARDED_RESPONSE_HEADERS) {
            upstreamHeaders.firstValue(name).ifPresent(v -> builder.header(name, v));
        }
    }

    /**
     * Converts a buffered upstream {@link HttpResponse} into a JAX-RS {@link Response},
     * preserving HTTP status, {@code Content-Type}, and model metadata headers.
     *
     * @param upstream buffered upstream response.
     * @return JAX-RS response.
     */
    public static Response toJaxRsResponse(HttpResponse<byte[]> upstream) {
        String contentType = upstream.headers()
                .firstValue(HttpHeaders.CONTENT_TYPE)
                .orElse(MediaType.APPLICATION_JSON);
        Response.ResponseBuilder builder = Response.status(upstream.statusCode())
                .type(contentType);
        copyMetadataHeaders(upstream.headers(), builder);
        byte[] bytes = upstream.body();
        if (bytes != null && bytes.length > 0) {
            builder.entity(bytes);
        }
        return builder.build();
    }

    private HttpRequest buildRequest(
            String method,
            String pathAndQuery,
            byte[] body,
            String contentType,
            String accept,
            Map<String, String> extraHeaders,
            boolean applyRequestTimeout
    ) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(resolve(pathAndQuery));
        if (applyRequestTimeout && config.requestTimeoutSeconds() > 0) {
            builder.timeout(Duration.ofSeconds(config.requestTimeoutSeconds()));
        }
        HttpRequest.BodyPublisher publisher = (body != null && body.length > 0)
                ? HttpRequest.BodyPublishers.ofByteArray(body)
                : HttpRequest.BodyPublishers.noBody();
        builder.method(method.toUpperCase(Locale.ROOT), publisher);

        if (contentType != null && !contentType.isBlank()) {
            builder.header(HttpHeaders.CONTENT_TYPE, contentType);
        }
        if (accept != null && !accept.isBlank()) {
            builder.header(HttpHeaders.ACCEPT, accept);
        }
        if (extraHeaders != null) {
            for (var entry : extraHeaders.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null || k.isBlank() || v.isBlank()) {
                    continue;
                }
                if (HOP_BY_HOP_HEADERS.contains(k.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                builder.header(k, v);
            }
        }
        return builder.build();
    }

    @PreDestroy
    void shutdown() {
        httpClient.close();
        executor.shutdownNow();
    }
}
