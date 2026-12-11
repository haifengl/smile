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
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Reserve;
import jakarta.ws.rs.core.HttpHeaders;
import smile.auth.AuthContext;

/**
 * Default {@link PortalShellProvider} for standalone / Local AI deployments
 * (causes {@code GET /api/v1/portal/shell} to return {@code 404 Not Found}).
 *
 * @author Haifeng Li
 */
@Reserve
@Priority(1)
@ApplicationScoped
public class NoOpPortalShellProvider implements PortalShellProvider {
    @Override
    public Optional<Map<String, Object>> shell(AuthContext authContext, HttpHeaders headers) {
        return Optional.empty();
    }
}
