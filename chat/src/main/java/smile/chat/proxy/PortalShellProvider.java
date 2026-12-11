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
import jakarta.ws.rs.core.HttpHeaders;
import smile.auth.AuthContext;

/**
 * Optional SPI supplying the micro-frontend shell bootstrap payload for
 * {@code GET /api/v1/portal/shell}.
 *
 * <p>In standalone / Local AI mode the default {@link NoOpPortalShellProvider}
 * returns {@link Optional#empty()}, causing {@code GET /api/v1/portal/shell}
 * to return {@code 404 Not Found} so the UI renders in neutral standalone mode.
 *
 * @author Haifeng Li
 */
public interface PortalShellProvider {
    /**
     * Builds the shell JSON payload, or empty when no portal shell extension is active.
     *
     * @param authContext authenticated caller context.
     * @param headers     incoming HTTP headers.
     * @return shell payload map, or empty for standalone mode.
     */
    Optional<Map<String, Object>> shell(AuthContext authContext, HttpHeaders headers);
}
