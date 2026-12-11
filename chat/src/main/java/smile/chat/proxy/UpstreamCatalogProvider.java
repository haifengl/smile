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
import jakarta.ws.rs.core.Response;

/**
 * SPI providing the model catalog response for {@code GET /v1/models}.
 *
 * <p>The default implementation proxies {@code GET <upstream>/v1/models}.
 * Plugins (such as Cluster Portal) may override this bean to return an enriched
 * cluster model catalog across multiple inference engines.
 *
 * @author Haifeng Li
 */
public interface UpstreamCatalogProvider {
    /**
     * Lists available models in OpenAI {@code list} format.
     *
     * @param incomingHeaders incoming HTTP headers.
     * @return HTTP response carrying JSON model list.
     */
    Response listModels(HttpHeaders incomingHeaders);
}
