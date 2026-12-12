/*
 * Copyright (c) 2026 Haifeng Li. All rights reserved.
 *
 * SPDX-License-Identifier: BUSL-1.1
 *
 * This software is licensed under the Business Source License version 1.1 (BSL 1.1).
 * Use of this work is governed by the BSL 1.1 terms and conditions set forth in
 * the studio/LICENSE file (or LICENSE file in standalone distributions) and at
 * https://mariadb.com/bsl11.
 *
 * Use of this work is strictly for evaluation and/or non-production purposes.
 * For commercial production use, please contact sales@aihalo.dev.
 *
 * Effective on the Change Date (four years from the first publication of this
 * version), this file automatically converts to the GNU Affero General Public
 * License version 3.0 (AGPLv3) or later.
 */
package smile.studio.bot;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ioa.agent.email.EmailConfig;
import ioa.agent.email.SharedSecrets;
import ioa.agent.identity.CommercialEntitlementException;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.RequestCredentialProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import photos.sluice.secrets.SecretStore;
import smile.studio.EmailOAuthFlow;
import smile.studio.StudioConfig;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and integration tests for Phase 1 Unit U7: {@link StudioConfig} HTTPS/OIDC
 * fields, {@link HubClient} dynamic {@link RequestCredentialProvider} + 401 refresh
 * on REST and SSE streams, {@link HubManager} remote/HTTPS child-spawn guard,
 * {@link HubAgentEndpoint} OIDC wiring, and {@link EmailOAuthFlow} BYOA overloads.
 */
class HubClientOidcTest {

    @AfterEach
    void resetEntitlement() {
        EnterpriseEntitlement.setTestOverride(null);
    }

    @Test
    void studioConfigRoundTripsAgentHubAndHubInstanceOidcFields(@TempDir Path tempDir) throws Exception {
        // Given
        Path configPath = tempDir.resolve("studio.json");
        SecretStore secrets = SharedSecrets.storeForDirectory(tempDir.resolve("creds"));
        StudioConfig.AgentHub savedHub = new StudioConfig.AgentHub(
                true, "hub.corp.internal", 8443, StudioConfig.DEFAULT_HUB_ADMIN_TOKEN, false,
                "https://hub.corp.internal:8443/", "corp-okta", "https://hub.corp.internal");

        // When
        StudioConfig.save(configPath, StudioConfig.DEFAULT_INFERENCE_SERVER, savedHub, secrets);
        StudioConfig.AgentHub loaded = StudioConfig.parseAgentHub(configPath, secrets);

        // Then
        assertEquals("https://hub.corp.internal:8443", loaded.baseUrl());
        assertEquals("https://hub.corp.internal:8443", loaded.effectiveBaseUrl());
        assertEquals("hub.corp.internal", loaded.effectiveHost());
        assertTrue(loaded.usesHttps());
        assertTrue(loaded.usesOidc());
        assertEquals("corp-okta", loaded.ssoProfile());
        assertEquals("https://hub.corp.internal", loaded.oidcResource());

        // Named instances with OIDC fields
        Files.writeString(configPath, """
                {
                  "instances": {
                    "prod-hub": {
                      "baseUrl": "https://prod-hub.corp.internal/",
                      "ssoProfile": "corp-entra",
                      "oidcResource": "api://smile-hub"
                    },
                    "local-lab": "http://lab.internal:8890/"
                  }
                }
                """, StandardCharsets.UTF_8);
        Map<String, StudioConfig.HubInstance> instances = StudioConfig.parseInstances(configPath, secrets);
        assertEquals(2, instances.size());

        StudioConfig.HubInstance prod = instances.get("prod-hub");
        assertNotNull(prod);
        assertEquals("https://prod-hub.corp.internal", prod.baseUrl());
        assertTrue(prod.usesOidc());
        assertEquals("corp-entra", prod.ssoProfile());
        assertEquals("api://smile-hub", prod.oidcResource());

        StudioConfig.HubInstance lab = instances.get("local-lab");
        assertNotNull(lab);
        assertEquals("http://lab.internal:8890", lab.baseUrl());
        assertFalse(lab.usesOidc());
        assertNull(lab.ssoProfile());
    }

    @Test
    void hubClientRefreshesBearerOn401ForRestProtectedPagesAndSseReconnect() throws Exception {
        // Given
        List<String> restAuthHeaders = Collections.synchronizedList(new ArrayList<>());
        List<String> pageAuthHeaders = Collections.synchronizedList(new ArrayList<>());
        List<String> sseAuthHeaders = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger restCalls = new AtomicInteger();
        AtomicInteger sseCalls = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/v1/admin/runs", ex -> {
            restAuthHeaders.add(ex.getRequestHeaders().getFirst("Authorization"));
            if (restCalls.incrementAndGet() == 1) {
                sendText(ex, 401, "application/json", "{\"error\":\"expired\"}");
                return;
            }
            sendText(ex, 200, "application/json", "[]");
        });
        server.createContext("/v1/pages", ex -> {
            pageAuthHeaders.add(ex.getRequestHeaders().getFirst("Authorization"));
            sendText(ex, 200, "application/json",
                    "[{\"slug\":\"executive-brief\",\"title\":\"Brief\",\"path\":\"/v1/pages/executive-brief\",\"updatedAt\":\"\"}]");
        });
        server.createContext("/v1/admin/events/stream", ex -> {
            sseAuthHeaders.add(ex.getRequestHeaders().getFirst("Authorization"));
            int call = sseCalls.incrementAndGet();
            if (call == 1) {
                sendText(ex, 401, "application/json", "{\"error\":\"expired\"}");
                return;
            }
            sendText(ex, 200, "text/event-stream",
                    "event: SSO_REAUTH_REQUIRED\ndata: {\"type\":\"SSO_REAUTH_REQUIRED\",\"botId\":\"corp-okta\",\"timestamp\":\"2026-12-12T10:00:00Z\"}\n\n");
        });
        server.start();

        try {
            AtomicReference<String> currentToken = new AtomicReference<>("jwt-v1");
            AtomicInteger refreshes = new AtomicInteger();
            RequestCredentialProvider provider = new RequestCredentialProvider() {
                @Override
                public Optional<String> bearerToken() {
                    return Optional.of(currentToken.get());
                }

                @Override
                public void onUnauthorized() {
                    int n = refreshes.incrementAndGet();
                    currentToken.set("jwt-v" + (n + 1));
                }
            };

            HubClient client = new HubClient("http://127.0.0.1:" + port, provider);

            // When: REST call hits 401 -> refreshes once -> succeeds with jwt-v2
            var runsResp = client.get("/v1/admin/runs?limit=5", true);
            assertEquals(200, runsResp.statusCode());
            assertEquals(List.of("Bearer jwt-v1", "Bearer jwt-v2"), restAuthHeaders);
            assertEquals(1, refreshes.get());

            // And: protected /v1/pages receives the fresh Bearer token
            var pages = client.listPages();
            assertEquals(1, pages.size());
            assertEquals("executive-brief", pages.getFirst().slug());
            assertEquals(List.of("Bearer jwt-v2"), pageAuthHeaders);

            // And: SSE stream hits 401 -> refreshes once -> retries with jwt-v3 and delivers event
            List<HubClient.BotStreamEvent> events = new ArrayList<>();
            client.streamEvents(events::add);
            assertEquals(1, events.size());
            assertEquals("SSO_REAUTH_REQUIRED", events.getFirst().type());
            assertEquals("corp-okta", events.getFirst().botId());
            assertEquals(List.of("Bearer jwt-v2", "Bearer jwt-v3"), sseAuthHeaders);
            assertEquals(2, refreshes.get());

            // And: subsequent SSE reconnect evaluates fresh bearerToken() dynamically
            currentToken.set("jwt-v4");
            events.clear();
            client.streamEvents(events::add);
            assertEquals(1, events.size());
            assertEquals(List.of("Bearer jwt-v2", "Bearer jwt-v3", "Bearer jwt-v4"), sseAuthHeaders);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void hubManagerNeverSpawnsLocalProcessForRemoteHostOrHttpsAndFailsClosedUnlicensed() {
        // Given: an unreachable remote host (port 1 on non-loopback)
        HubManager manager = HubManager.getInstance();
        StudioConfig.AgentHub remoteCfg = new StudioConfig.AgentHub(
                true, "hub.nonexistent.invalid", 8890, "secret", false);

        // When / Then: start() returns false without spawning a local child process
        assertFalse(manager.start(remoteCfg));
        assertNull(manager.panel().getProcess());

        // Given: an unreachable HTTPS localhost URL
        StudioConfig.AgentHub httpsCfg = new StudioConfig.AgentHub(
                true, "localhost", 1, "secret", false, "https://localhost:1", null, null);
        assertFalse(manager.start(httpsCfg));
        assertNull(manager.panel().getProcess());

        // Given: an OIDC-configured AgentHub when unlicensed -> fails closed immediately
        EnterpriseEntitlement.setTestOverride(() -> false);
        StudioConfig.AgentHub oidcCfg = new StudioConfig.AgentHub(
                true, "hub.corp.internal", 8443, "", false,
                "https://hub.corp.internal", "corp-okta", "https://hub.corp.internal");
        assertThrows(CommercialEntitlementException.class, () -> HubManager.createClient(oidcCfg));
        assertThrows(CommercialEntitlementException.class, () -> manager.start(oidcCfg));

        // And: EmailOAuthFlow BYOA overloads fail closed when unlicensed
        assertThrows(CommercialEntitlementException.class, () -> EmailOAuthFlow.loginWithMicrosoft(
                "alice@contoso.example", "byoa-client-id", "byoa-secret", "contoso.onmicrosoft.com",
                Duration.ofSeconds(1)));
        assertThrows(CommercialEntitlementException.class, () -> EmailOAuthFlow.loginWithProvider(
                EmailConfig.Provider.GMAIL, "alice@corp.example", "byoa-google-id", "byoa-google-sec", null,
                Duration.ofSeconds(1)));
    }

    private static void sendText(HttpExchange ex, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
