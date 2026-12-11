/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat.proxy;

import jakarta.ws.rs.core.HttpHeaders;
import smile.auth.AuthContext;

/**
 * Per-request metadata passed to {@link UpstreamAuthSupplier} when constructing
 * headers for an upstream inference call.
 *
 * @param method          HTTP method ({@code GET}, {@code POST}, etc.).
 * @param path            request path starting with {@code /v1/...}.
 * @param conversationId  optional external conversation id (forwarded as {@code x-session-id} for KV affinity).
 * @param authContext     current caller's authentication context (may be {@code null} on internal loopback hops).
 * @param incomingHeaders incoming HTTP headers from the client (may be {@code null}).
 */
public record UpstreamRequestContext(
        String method,
        String path,
        String conversationId,
        AuthContext authContext,
        HttpHeaders incomingHeaders
) { }
