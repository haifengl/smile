/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat.proxy;

import java.util.Map;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Reserve;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import smile.auth.AuthContext;

/**
 * Default {@link UpstreamCatalogProvider} proxying {@code GET <upstream>/v1/models}.
 *
 * @author Haifeng Li
 */
@Reserve
@Priority(1)
@ApplicationScoped
public class DefaultUpstreamCatalogProvider implements UpstreamCatalogProvider {

    @Inject
    UpstreamInferenceClient client;

    @Inject
    UpstreamAuthSupplier authSupplier;

    @Inject
    AuthContext authContext;

    @Override
    public Response listModels(HttpHeaders incomingHeaders) {
        Map<String, String> headers = authSupplier.headers(
                new UpstreamRequestContext("GET", "/v1/models", null, authContext, incomingHeaders));
        var upstream = client.forward("GET", "/v1/models", null, null, MediaType.APPLICATION_JSON, headers);
        return UpstreamInferenceClient.toJaxRsResponse(upstream);
    }
}
