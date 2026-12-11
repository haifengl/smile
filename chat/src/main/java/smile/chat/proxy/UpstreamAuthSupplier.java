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

/**
 * SPI supplying authentication and routing headers attached to every upstream
 * inference request made by {@link UpstreamInferenceClient}.
 *
 * <p>The default implementation attaches the optional static {@code smile.chat.upstream.api-key}
 * and {@code x-session-id}. Plugins (such as Cluster Portal) may override this bean
 * via {@code @Alternative @Priority} to inject service keys and identity headers.
 *
 * @author Haifeng Li
 */
public interface UpstreamAuthSupplier {
    /**
     * Computes headers to add to the upstream HTTP request.
     *
     * @param context request context.
     * @return map of header name to header value (never {@code null}).
     */
    Map<String, String> headers(UpstreamRequestContext context);
}
