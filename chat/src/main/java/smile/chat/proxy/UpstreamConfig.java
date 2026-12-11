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

import java.util.Optional;
import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;

/**
 * Configuration for the upstream inference engine proxied by {@code smile-chat}
 * ({@code smile.chat.upstream.*}).
 *
 * @author Haifeng Li
 */
@ConfigMapping(prefix = "smile.chat.upstream")
public interface UpstreamConfig {
    /**
     * Base URL of the upstream inference engine (e.g. {@code http://127.0.0.1:8888},
     * {@code http://serve:8080}, or an in-cluster Envoy Gateway ClusterIP).
     */
    @WithDefault("http://127.0.0.1:8888")
    String url();

    /**
     * Optional static bearer token / API key forwarded to the upstream engine.
     */
    @WithName("api-key")
    Optional<String> apiKey();

    /**
     * TCP/TLS connect timeout in seconds.
     */
    @WithDefault("10")
    @WithName("connect-timeout-seconds")
    int connectTimeoutSeconds();

    /**
     * Non-streaming request timeout in seconds.
     */
    @WithDefault("300")
    @WithName("request-timeout-seconds")
    int requestTimeoutSeconds();

    /**
     * Whether {@code POST /v1/smile/.../update} online model updates are permitted through
     * the proxy. Set to {@code false} in multi-replica clusters where single-pod
     * online weight mutation is unsafe.
     */
    @WithDefault("true")
    @WithName("allow-online-update")
    boolean allowOnlineUpdate();
}
