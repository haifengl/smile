/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat.proxy;

import java.util.LinkedHashMap;
import java.util.Map;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Reserve;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;

/**
 * Default {@link UpstreamAuthSupplier} for standalone and Local AI deployments.
 *
 * <p>Attaches {@code Authorization: Bearer <api-key>} when {@code smile.chat.upstream.api-key}
 * (or {@code SMILE_UPSTREAM_API_KEY}) is configured, passes through caller-supplied
 * {@code Authorization} when no static key is set, and sets {@code x-session-id}
 * from the active conversation id to preserve KV-cache affinity.
 *
 * @author Haifeng Li
 */
@Reserve
@Priority(1)
@ApplicationScoped
public class DefaultUpstreamAuthSupplier implements UpstreamAuthSupplier {

    private final UpstreamConfig config;

    @Inject
    public DefaultUpstreamAuthSupplier(UpstreamConfig config) {
        this.config = config;
    }

    @Override
    public Map<String, String> headers(UpstreamRequestContext context) {
        Map<String, String> out = new LinkedHashMap<>();
        String apiKey = resolveApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            out.put(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey.trim());
        } else if (context != null && context.incomingHeaders() != null) {
            String auth = context.incomingHeaders().getHeaderString(HttpHeaders.AUTHORIZATION);
            if (auth != null && !auth.isBlank()) {
                out.put(HttpHeaders.AUTHORIZATION, auth);
            }
        }
        if (context != null && context.conversationId() != null && !context.conversationId().isBlank()) {
            out.put("x-session-id", context.conversationId());
        }
        return out;
    }

    private String resolveApiKey() {
        if (config != null && config.apiKey().isPresent() && !config.apiKey().get().isBlank()) {
            return config.apiKey().get();
        }
        String env = System.getenv("SMILE_UPSTREAM_API_KEY");
        return (env != null && !env.isBlank()) ? env : null;
    }
}
