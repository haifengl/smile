/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat.proxy;

import java.time.Duration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Liveness;
import org.eclipse.microprofile.health.Readiness;

/**
 * Health checks for {@code smile-chat} exposed at {@code /q/health/live}
 * and {@code /q/health/ready}.
 *
 * @author Haifeng Li
 */
@ApplicationScoped
public class ChatHealthCheck {

    @Liveness
    @ApplicationScoped
    public static class Live implements HealthCheck {
        @Override
        public HealthCheckResponse call() {
            return HealthCheckResponse.up("smile-chat-liveness");
        }
    }

    @Readiness
    @ApplicationScoped
    public static class Ready implements HealthCheck {
        private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
        private final UpstreamInferenceClient upstream;

        @Inject
        public Ready(UpstreamInferenceClient upstream) {
            this.upstream = upstream;
        }

        @Override
        public HealthCheckResponse call() {
            boolean reachable = upstream.isReachable(PROBE_TIMEOUT);
            return HealthCheckResponse.named("smile-chat-readiness")
                    .withData("upstream_url", upstream.baseUrl())
                    .withData("upstream_reachable", reachable)
                    .status(reachable)
                    .build();
        }
    }
}
