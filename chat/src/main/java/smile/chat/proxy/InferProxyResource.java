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

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpResponse;
import java.util.Locale;
import java.util.Map;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriInfo;
import io.smallrye.common.annotation.RunOnVirtualThread;
import smile.auth.AuthContext;

/**
 * Proxies {@code /v1/models}, {@code /v1/smile/*}, and {@code /v1/onnx/*}
 * inference and read-only metadata endpoints to the configured upstream
 * inference engine for the {@code /infer/} workbench and unified single-port
 * Local AI deployments.
 *
 * <p>Management routes on {@code smile-serve} ({@code /v1/models/load},
 * {@code /reload}, {@code /unload}, and alias {@code PUT}/{@code DELETE}) are
 * never proxied through this public surface, and path segments are validated to
 * prevent path-traversal bypasses against loopback {@code @LocalhostOnly} checks.
 *
 * @author Haifeng Li
 */
@Path("/v1")
@RunOnVirtualThread
public class InferProxyResource {

    @Inject
    UpstreamConfig upstreamConfig;

    @Inject
    UpstreamInferenceClient client;

    @Inject
    UpstreamCatalogProvider catalogProvider;

    @Inject
    UpstreamAuthSupplier authSupplier;

    @Inject
    AuthContext authContext;

    /**
     * Lists available models across LLM, SMILE, and ONNX runtimes.
     *
     * @param headers incoming HTTP headers.
     * @return OpenAI-compatible model list JSON.
     */
    @GET
    @Path("/models")
    public Response listModels(@Context HttpHeaders headers) {
        return catalogProvider.listModels(headers);
    }

    /**
     * Retrieves details for a single model by id.
     *
     * @param id      model id (may contain slashes such as {@code org/repo}).
     * @param uriInfo request URI info.
     * @param headers incoming HTTP headers.
     * @return upstream model detail response.
     */
    @GET
    @Path("/models/{id:.+}")
    public Response getModel(@PathParam("id") String id,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        String target = resolveSafePath("/v1/models/", id);
        return proxyBuffered("GET", target, null, uriInfo, headers);
    }

    /** Proxies {@code GET /v1/smile/{path}} (model metadata, versions, and health). */
    @GET
    @Path("/smile/{path:.+}")
    public Response getSmile(@PathParam("path") String path,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        String target = resolveSafePath("/v1/smile/", path);
        return proxyBuffered("GET", target, null, uriInfo, headers);
    }

    /**
     * Proxies {@code POST /v1/smile/{path}} for prediction, batch streaming, SHAP,
     * and (when {@code smile.chat.upstream.allow-online-update=true}) online model
     * updates ({@code .../update} and {@code .../update/stream}).
     *
     * <p>Management endpoints ({@code /reload}, {@code /unload}) are rejected with
     * {@code 403 Forbidden}.
     */
    @POST
    @Path("/smile/{path:.+}")
    public Response postSmile(@PathParam("path") String path,
                              byte[] body,
                              @Context UriInfo uriInfo,
                              @Context HttpHeaders headers) {
        String target = resolveSafePath("/v1/smile/", path);
        String[] segments = path.split("/");
        if (isOnlineUpdateSegments(segments)) {
            if (!upstreamConfig.allowOnlineUpdate()) {
                return Response.status(Response.Status.METHOD_NOT_ALLOWED)
                        .type(MediaType.APPLICATION_JSON)
                        .entity("{\"error\":{\"message\":\"Online model updates are disabled on this deployment\","
                                + "\"type\":\"invalid_request_error\",\"code\":405}}")
                        .build();
            }
            return proxyPossiblyStreaming("POST", target, body, uriInfo, headers);
        }
        if (!isPredictionSegments(segments)) {
            throw new ForbiddenException("Management endpoint is not exposed via the inference proxy");
        }
        return proxyPossiblyStreaming("POST", target, body, uriInfo, headers);
    }

    /** Proxies {@code GET /v1/onnx/{path}} (ONNX model metadata, versions, and health). */
    @GET
    @Path("/onnx/{path:.+}")
    public Response getOnnx(@PathParam("path") String path,
                            @Context UriInfo uriInfo,
                            @Context HttpHeaders headers) {
        String target = resolveSafePath("/v1/onnx/", path);
        return proxyBuffered("GET", target, null, uriInfo, headers);
    }

    /**
     * Proxies {@code POST /v1/onnx/{path}} (tensor JSON or image multipart/binary
     * inference and streaming). Management endpoints ({@code /reload}, {@code /unload})
     * are rejected with {@code 403 Forbidden}.
     */
    @POST
    @Path("/onnx/{path:.+}")
    public Response postOnnx(@PathParam("path") String path,
                             byte[] body,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        String target = resolveSafePath("/v1/onnx/", path);
        String[] segments = path.split("/");
        if (!isPredictionSegments(segments)) {
            throw new ForbiddenException("Management endpoint is not exposed via the inference proxy");
        }
        return proxyPossiblyStreaming("POST", target, body, uriInfo, headers);
    }

    /**
     * Validates a relative proxy subpath and builds a normalized upstream path
     * strictly under {@code prefix}. Rejects traversal ({@code .}, {@code ..}),
     * percent-encoded traversal/separators, query/fragment injection, backslashes,
     * whitespace, and control characters.
     */
    static String resolveSafePath(String prefix, String subpath) {
        if (subpath == null || subpath.isEmpty()) {
            throw new BadRequestException("Model path must not be empty");
        }
        String lower = subpath.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")) {
            throw new BadRequestException("Illegal encoded sequence in model path");
        }
        for (int i = 0; i < subpath.length(); i++) {
            char c = subpath.charAt(i);
            if (c <= 0x20 || c == 0x7F || c == '\\' || c == '?' || c == '#') {
                throw new BadRequestException("Illegal character in model path");
            }
        }
        String[] segments = subpath.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new BadRequestException("Illegal path segment in model path");
            }
        }
        String candidate = prefix + subpath;
        URI normalized;
        try {
            normalized = URI.create(candidate).normalize();
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Malformed model path");
        }
        String normPath = normalized.getRawPath();
        if (normPath == null || !normPath.startsWith(prefix) || !normPath.equals(candidate)) {
            throw new BadRequestException("Model path escapes allowed prefix");
        }
        return candidate;
    }

    /**
     * Returns {@code true} for allowed prediction subpaths:
     * {@code {id}}, {@code {id}/stream}, {@code {id}/versions/{v}},
     * {@code {id}/versions/{v}/stream}, {@code {id}/aliases/{a}},
     * or {@code {id}/aliases/{a}/stream}.
     */
    static boolean isPredictionSegments(String[] segments) {
        if (segments.length == 1) {
            return true;
        }
        if (segments.length == 2) {
            return "stream".equals(segments[1]);
        }
        if (segments.length == 3) {
            return "versions".equals(segments[1]) || "aliases".equals(segments[1]);
        }
        if (segments.length == 4) {
            return ("versions".equals(segments[1]) || "aliases".equals(segments[1]))
                    && "stream".equals(segments[3]);
        }
        return false;
    }

    /**
     * Returns {@code true} for SMILE online-update subpaths:
     * {@code {id}/update[/stream]}, {@code {id}/versions/{v}/update[/stream]},
     * or {@code {id}/aliases/{a}/update[/stream]}.
     */
    static boolean isOnlineUpdateSegments(String[] segments) {
        if (segments.length == 2) {
            return "update".equals(segments[1]);
        }
        if (segments.length == 3) {
            return "update".equals(segments[1]) && "stream".equals(segments[2]);
        }
        if (segments.length == 4) {
            return ("versions".equals(segments[1]) || "aliases".equals(segments[1]))
                    && "update".equals(segments[3]);
        }
        if (segments.length == 5) {
            return ("versions".equals(segments[1]) || "aliases".equals(segments[1]))
                    && "update".equals(segments[3])
                    && "stream".equals(segments[4]);
        }
        return false;
    }

    /**
     * Reusable buffered proxy helper (also callable from portal BFF plugins).
     */
    public Response proxyBuffered(String method, String basePath, byte[] body,
                                  UriInfo uriInfo, HttpHeaders headers) {
        String pathAndQuery = appendQuery(basePath, uriInfo);
        String contentType = headers != null ? headers.getHeaderString(HttpHeaders.CONTENT_TYPE) : null;
        String accept = headers != null ? headers.getHeaderString(HttpHeaders.ACCEPT) : null;
        Map<String, String> extra = authSupplier.headers(
                new UpstreamRequestContext(method, basePath, null, authContext, headers));
        var upstream = client.forward(method, pathAndQuery, body, contentType, accept, extra);
        return UpstreamInferenceClient.toJaxRsResponse(upstream);
    }

    /**
     * Reusable streaming-aware proxy helper for {@code /v1/smile/*} and {@code /v1/onnx/*}.
     */
    public Response proxyPossiblyStreaming(String method, String basePath, byte[] body,
                                           UriInfo uriInfo, HttpHeaders headers) {
        String pathAndQuery = appendQuery(basePath, uriInfo);
        String contentType = headers != null ? headers.getHeaderString(HttpHeaders.CONTENT_TYPE) : null;
        String accept = headers != null ? headers.getHeaderString(HttpHeaders.ACCEPT) : null;
        Map<String, String> extra = authSupplier.headers(
                new UpstreamRequestContext(method, basePath, null, authContext, headers));
        HttpResponse<InputStream> upstream = client.forwardStream(
                method, pathAndQuery, body, contentType, accept, extra);
        String respType = upstream.headers()
                .firstValue(HttpHeaders.CONTENT_TYPE)
                .orElse(MediaType.APPLICATION_JSON);
        InputStream stream = upstream.body();
        StreamingOutput entity = (OutputStream out) -> {
            try (InputStream in = stream) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                    out.flush();
                }
            }
        };
        Response.ResponseBuilder builder = Response.status(upstream.statusCode())
                .type(respType)
                .entity(entity);
        UpstreamInferenceClient.copyMetadataHeaders(upstream.headers(), builder);
        return builder.build();
    }

    private static String appendQuery(String basePath, UriInfo uriInfo) {
        if (uriInfo != null && uriInfo.getRequestUri() != null) {
            String rawQuery = uriInfo.getRequestUri().getRawQuery();
            if (rawQuery != null && !rawQuery.isBlank()) {
                return basePath + "?" + rawQuery;
            }
        }
        return basePath;
    }
}
