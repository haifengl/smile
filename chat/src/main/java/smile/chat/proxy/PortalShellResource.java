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
import java.util.Optional;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import io.smallrye.common.annotation.RunOnVirtualThread;
import smile.auth.AuthContext;

/**
 * Optional micro-frontend shell bootstrap endpoint at {@code GET /api/v1/portal/shell}.
 *
 * <p>Returns {@code 404 Not Found} in standalone / Local AI deployments where no
 * {@link PortalShellProvider} extension plugin is installed.
 *
 * @author Haifeng Li
 */
@Path("/api/v1/portal")
@RunOnVirtualThread
public class PortalShellResource {

    @Inject
    PortalShellProvider portalShellProvider;

    @Inject
    AuthContext authContext;

    /**
     * Returns the micro-frontend shell configuration when a portal plugin is active,
     * or {@code 404 Not Found} in standalone mode.
     *
     * @param headers HTTP request headers.
     * @return {@code 200 OK} shell JSON or {@code 404 Not Found}.
     */
    @GET
    @Path("/shell")
    @Produces(MediaType.APPLICATION_JSON)
    public Response shell(@Context HttpHeaders headers) {
        Optional<Map<String, Object>> payload = portalShellProvider != null
                ? portalShellProvider.shell(authContext, headers)
                : Optional.empty();
        if (payload.isEmpty()) {
            return Response.status(Response.Status.NOT_FOUND)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"error\":\"portal_shell_not_configured\"}")
                    .build();
        }
        return Response.ok(payload.get())
                .header("Cache-Control", "private, max-age=15")
                .build();
    }
}
