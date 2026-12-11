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
import java.net.http.HttpResponse;
import java.util.Map;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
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
 * endpoints to the configured upstream inference engine for the {@code /infer/}
 * workbench and unified single-port Local AI deployments.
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
        return proxyBuffered("GET", "/v1/models/" + id, null, uriInfo, headers);
    }

    /** Proxies {@code GET /v1/smile/{path}} (model metadata and schema). */
    @GET
    @Path("/smile/{path:.*}")
    public Response getSmile(@PathParam("path") String path,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        return proxyBuffered("GET", "/v1/smile/" + path, null, uriInfo, headers);
    }

    /** Proxies {@code POST /v1/smile/{path}} (single, batch/streaming, and SHAP inference). */
    @POST
    @Path("/smile/{path:.*}")
    public Response postSmile(@PathParam("path") String path,
                              byte[] body,
                              @Context UriInfo uriInfo,
                              @Context HttpHeaders headers) {
        return proxyPossiblyStreaming("POST", "/v1/smile/" + path, body, uriInfo, headers);
    }

    /**
     * Proxies {@code PUT /v1/smile/{path}} (online model update) when
     * {@code smile.chat.upstream.allow-online-update=true}, or returns {@code 405 Method Not Allowed}
     * in multi-replica clusters.
     */
    @PUT
    @Path("/smile/{path:.*}")
    public Response putSmile(@PathParam("path") String path,
                             byte[] body,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        if (!upstreamConfig.allowOnlineUpdate()) {
            return Response.status(Response.Status.METHOD_NOT_ALLOWED)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"error\":{\"message\":\"Online model updates are disabled on this deployment\","
                            + "\"type\":\"invalid_request_error\",\"code\":405}}")
                    .build();
        }
        return proxyBuffered("PUT", "/v1/smile/" + path, body, uriInfo, headers);
    }

    /** Proxies {@code DELETE /v1/smile/{path}}. */
    @DELETE
    @Path("/smile/{path:.*}")
    public Response deleteSmile(@PathParam("path") String path,
                                @Context UriInfo uriInfo,
                                @Context HttpHeaders headers) {
        return proxyBuffered("DELETE", "/v1/smile/" + path, null, uriInfo, headers);
    }

    /** Proxies {@code GET /v1/onnx/{path}} (ONNX model metadata and tensor signatures). */
    @GET
    @Path("/onnx/{path:.*}")
    public Response getOnnx(@PathParam("path") String path,
                            @Context UriInfo uriInfo,
                            @Context HttpHeaders headers) {
        return proxyBuffered("GET", "/v1/onnx/" + path, null, uriInfo, headers);
    }

    /** Proxies {@code POST /v1/onnx/{path}} (tensor JSON or image multipart/binary inference). */
    @POST
    @Path("/onnx/{path:.*}")
    public Response postOnnx(@PathParam("path") String path,
                             byte[] body,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders headers) {
        return proxyPossiblyStreaming("POST", "/v1/onnx/" + path, body, uriInfo, headers);
    }

    /** Proxies {@code DELETE /v1/onnx/{path}}. */
    @DELETE
    @Path("/onnx/{path:.*}")
    public Response deleteOnnx(@PathParam("path") String path,
                               @Context UriInfo uriInfo,
                               @Context HttpHeaders headers) {
        return proxyBuffered("DELETE", "/v1/onnx/" + path, null, uriInfo, headers);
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
        return Response.status(upstream.statusCode())
                .type(respType)
                .entity(entity)
                .build();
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
