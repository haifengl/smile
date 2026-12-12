/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import io.smallrye.mutiny.subscription.Cancellable;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.eclipse.microprofile.context.ManagedExecutor;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import smile.auth.AuthConfig;
import smile.auth.AuthContext;
import smile.auth.AuthMeResponse;
import smile.auth.AuthProviderKind;
import smile.auth.GoogleOAuthService;
import smile.auth.MicrosoftOAuthService;
import smile.auth.OidcPrincipal;
import smile.auth.User;
import smile.chat.agent.ChatAgentBridge;
import smile.chat.agent.InternalAgentAuth;
import smile.chat.agent.NoOpChatAgentBridge;
import smile.chat.proxy.ChatProxyResource;
import smile.llm.ChatCompletion;
import smile.llm.Message;
import smile.llm.Role;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Google/Microsoft OAuth 2.0 + S256 PKCE flows and the
 * strict {@code REQ-KIRIN-03} OAuth activation gate in {@link ChatProxyResource}.
 */
public class OAuthAndAgentGateTest {

    @Test
    public void testAuthContextIsOAuthUserGate() {
        AuthContext ctx = new AuthContext();
        assertFalse(ctx.isLoggedIn());
        assertFalse(ctx.isOAuthUser());

        // Localhost auto-login 'me' user must never qualify as an OAuth user
        User localMe = new User();
        localMe.id = 1L;
        localMe.externalId = "me";
        localMe.displayName = "Me";
        localMe.authProvider = AuthProviderKind.LOCAL;
        ctx.setUser(localMe, true);
        assertTrue(ctx.isLoggedIn());
        assertTrue(ctx.isLocalMeAuto());
        assertFalse(ctx.isOAuthUser());

        // Even if localMeAuto is false (e.g. session cookie for 'me'), LOCAL provider is not OAuth
        ctx.setUser(localMe, false);
        assertFalse(ctx.isOAuthUser());

        // Google OAuth user qualifies
        User googleUser = new User();
        googleUser.id = 2L;
        googleUser.externalId = "google-sub-123";
        googleUser.email = "alice@gmail.com";
        googleUser.displayName = "Alice";
        googleUser.authProvider = AuthProviderKind.GOOGLE;
        ctx.setUser(googleUser, false);
        assertTrue(ctx.isLoggedIn());
        assertFalse(ctx.isLocalMeAuto());
        assertTrue(ctx.isOAuthUser());

        // Microsoft OAuth user qualifies
        User msUser = new User();
        msUser.id = 3L;
        msUser.externalId = "ms:bob-id-456";
        msUser.email = "bob@outlook.com";
        msUser.displayName = "Bob";
        msUser.authProvider = AuthProviderKind.MICROSOFT;
        ctx.setUser(msUser, false);
        assertTrue(ctx.isLoggedIn());
        assertTrue(ctx.isOAuthUser());

        // Browser OIDC session user qualifies for kirin (4-tool scoped mode)
        User oidcUser = new User();
        oidcUser.id = 4L;
        oidcUser.externalId = "oidc:0123456789abcdef:carol";
        oidcUser.email = "carol@corp.example";
        oidcUser.displayName = "Carol";
        oidcUser.authProvider = AuthProviderKind.OIDC;
        OidcPrincipal browserPrincipal = new OidcPrincipal(
                "https://idp.corp.example", "carol", oidcUser.externalId,
                oidcUser.email, oidcUser.displayName, null, Set.of("analyst"),
                false, 4L, Instant.now().plusSeconds(3600), false);
        ctx.setOidcPrincipal(browserPrincipal, oidcUser);
        assertTrue(ctx.isLoggedIn());
        assertTrue(ctx.isOidcAuthenticated());
        assertFalse(ctx.isBearerTokenAuth());
        assertTrue(ctx.isOAuthUser());

        // M2M / Studio Bearer JWT caller does NOT qualify for server-side kirin
        OidcPrincipal bearerPrincipal = new OidcPrincipal(
                "https://idp.corp.example", "svc-studio", oidcUser.externalId,
                oidcUser.email, oidcUser.displayName, null, Set.of("smile-admin"),
                true, null, Instant.now().plusSeconds(3600), true);
        ctx.setOidcPrincipal(bearerPrincipal, oidcUser);
        assertTrue(ctx.isLoggedIn());
        assertTrue(ctx.isBearerTokenAuth());
        assertTrue(ctx.hasAdminRole());
        assertFalse(ctx.isOAuthUser());

        // Cold-cache browser OIDC session (user == null pending lazy upsert) MUST still qualify
        ctx.setOidcPrincipal(browserPrincipal, null);
        assertTrue(ctx.isLoggedIn());
        assertNull(ctx.user());
        assertTrue(ctx.isOidcAuthenticated());
        assertFalse(ctx.isBearerTokenAuth());
        assertTrue(ctx.isOAuthUser());

        // Cold-cache Bearer JWT caller (user == null, fromBearerToken == true) MUST NOT qualify
        ctx.setOidcPrincipal(bearerPrincipal, null);
        assertTrue(ctx.isLoggedIn());
        assertNull(ctx.user());
        assertTrue(ctx.isBearerTokenAuth());
        assertFalse(ctx.isOAuthUser());
    }

    @Test
    public void testShouldRouteToKirinAgentEnforcesStrictOAuthGate() {
        ChatProxyResource resource = new ChatProxyResource();
        AuthContext authContext = new AuthContext();
        resource.authContext = authContext;

        ChatAgentBridge activeBridge = new ChatAgentBridge() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<OAuthAppCredentials> resolveOAuthCredentials(
                    AuthProviderKind provider, String id, String secret, String tenant) {
                return Optional.empty();
            }

            @Override
            public void onOAuthLogin(User user, OAuthLoginPayload payload) {
            }

            @Override
            public ChatCompletion complete(
                    User user, CompletionRequest req, int port, String model, Consumer<String> sink) {
                return null;
            }
        };
        resource.agentBridge = activeBridge;

        CompletionRequest plainRequest = new CompletionRequest();
        plainRequest.messages = new Message[] { new Message(Role.user, "Check my calendar today") };
        HttpHeaders normalHeaders = stubHeaders(null);

        // 1. Unauthenticated guest -> false
        assertFalse(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));

        // 2. Localhost auto-login 'me' -> false
        User localMe = new User();
        localMe.id = 1L;
        localMe.externalId = "me";
        localMe.authProvider = AuthProviderKind.LOCAL;
        authContext.setUser(localMe, true);
        assertFalse(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));

        // 3. Google OAuth user -> true
        User googleUser = new User();
        googleUser.id = 2L;
        googleUser.externalId = "g-123";
        googleUser.email = "alice@gmail.com";
        googleUser.authProvider = AuthProviderKind.GOOGLE;
        authContext.setUser(googleUser, false);
        assertTrue(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));

        // 4. Hardened internal loopback hop:
        //    - Spoofed bare "true" MUST NOT be treated as an internal hop
        resource.routingContext = mockRoutingContext("127.0.0.1");
        HttpHeaders spoofedHeaders = stubHeaders(null, "true");
        assertFalse(resource.isInternalAgentHop(spoofedHeaders));
        assertTrue(resource.shouldRouteToKirinAgent(spoofedHeaders, plainRequest));

        //    - Valid per-process secret on remote IP MUST NOT be treated as internal hop
        resource.routingContext = mockRoutingContext("10.0.0.99");
        HttpHeaders validTokenHeaders = stubHeaders(InternalAgentAuth.token(), null);
        assertFalse(resource.isInternalAgentHop(validTokenHeaders));
        assertTrue(resource.shouldRouteToKirinAgent(validTokenHeaders, plainRequest));

        //    - Valid per-process secret on loopback IS treated as internal hop (prevents recursion)
        resource.routingContext = mockRoutingContext("127.0.0.1");
        assertTrue(resource.isInternalAgentHop(validTokenHeaders));
        assertFalse(resource.shouldRouteToKirinAgent(validTokenHeaders, plainRequest));

        // 5. Microsoft OAuth user -> true
        User msUser = new User();
        msUser.id = 3L;
        msUser.externalId = "ms:456";
        msUser.email = "bob@contoso.com";
        msUser.authProvider = AuthProviderKind.MICROSOFT;
        authContext.setUser(msUser, false);
        assertTrue(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));

        // 5b. Cold-cache cluster OIDC browser session (user == null, fromBearerToken == false) -> true
        OidcPrincipal coldBrowserPrincipal = new OidcPrincipal(
                "https://idp.corp.example", "dave", "oidc:idp:dave",
                "dave@corp.example", "Dave", null, Set.of("analyst"),
                false, null, Instant.now().plusSeconds(3600), false);
        authContext.setOidcPrincipal(coldBrowserPrincipal, null);
        assertTrue(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));

        // 5c. Cold-cache M2M Bearer JWT (user == null, fromBearerToken == true) -> false
        OidcPrincipal coldBearerPrincipal = new OidcPrincipal(
                "https://idp.corp.example", "svc-api", "oidc:idp:svc-api",
                null, "svc-api", null, Set.of("smile-admin"),
                true, null, Instant.now().plusSeconds(3600), true);
        authContext.setOidcPrincipal(coldBearerPrincipal, null);
        assertFalse(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));

        // Restore OAuth user for kill-switch and NoOp checks
        authContext.setUser(msUser, false);

        // 5d. Runtime kill-switch (smile.chat.agent.enabled=false) -> false even for OAuth user
        resource.agentEnabled = false;
        assertFalse(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));
        resource.agentEnabled = true;

        // 6. Non-GPU build (NoOpChatAgentBridge) -> false even for OAuth user
        resource.agentBridge = new NoOpChatAgentBridge();
        assertFalse(resource.shouldRouteToKirinAgent(normalHeaders, plainRequest));
    }

    @Test
    public void testStreamKirinAgentCancelsInFlightWorkerOnClientDisconnect() throws Exception {
        ChatProxyResource resource = new ChatProxyResource();
        AuthContext authContext = new AuthContext();
        OidcPrincipal browserPrincipal = new OidcPrincipal(
                "https://idp.corp.example", "erin", "oidc:idp:erin",
                "erin@corp.example", "Erin", null, Set.of("analyst"),
                false, null, Instant.now().plusSeconds(3600), false);
        authContext.setOidcPrincipal(browserPrincipal, null);
        resource.authContext = authContext;
        resource.routingContext = mockRoutingContext("127.0.0.1");

        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean sawInterruptedException = new AtomicBoolean(false);

        resource.agentBridge = new ChatAgentBridge() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<OAuthAppCredentials> resolveOAuthCredentials(
                    AuthProviderKind provider, String id, String secret, String tenant) {
                return Optional.empty();
            }

            @Override
            public void onOAuthLogin(User user, OAuthLoginPayload payload) {
            }

            @Override
            public ChatCompletion complete(
                    User user, CompletionRequest req, int port, String model, Consumer<String> sink) {
                return complete(user, req, port, model, null, sink, null);
            }

            @Override
            public ChatCompletion complete(
                    User user, CompletionRequest req, int port, String model,
                    AgentTurnContext context, Consumer<String> chunkSink, Consumer<String> statusSink) {
                started.countDown();
                try {
                    Thread.sleep(30_000L);
                } catch (InterruptedException e) {
                    sawInterruptedException.set(true);
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                }
                return null;
            }
        };

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            ManagedExecutor managedExecutor = (ManagedExecutor) Proxy.newProxyInstance(
                    ManagedExecutor.class.getClassLoader(),
                    new Class<?>[] { ManagedExecutor.class },
                    (proxy, method, args) -> method.invoke(pool, args));
            setField(resource, "executor", managedExecutor);
            setField(resource, "objectMapper", new ObjectMapper());

            CompletionRequest req = new CompletionRequest();
            req.model = "test-model";
            req.stream = true;
            req.messages = new Message[] { new Message(Role.user, "Long running tool call") };

            Cancellable sub = resource.completeStream(stubHeaders(null), req)
                    .subscribe().with(item -> { }, err -> { });

            assertTrue(started.await(5, TimeUnit.SECONDS), "Agent worker should have started");
            sub.cancel();
            assertTrue(interrupted.await(5, TimeUnit.SECONDS),
                    "Cancelling SSE stream must interrupt the in-flight agent worker thread");
            assertTrue(sawInterruptedException.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void testGoogleAndMicrosoftOAuthPkceAuthorizationUrls() throws Exception {
        ChatAgentBridge mockBridge = new ChatAgentBridge() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<OAuthAppCredentials> resolveOAuthCredentials(
                    AuthProviderKind provider, String id, String secret, String tenant) {
                if (provider == AuthProviderKind.GOOGLE) {
                    return Optional.of(new OAuthAppCredentials("built-in-google-id", "built-in-secret", null, true));
                }
                if (provider == AuthProviderKind.MICROSOFT) {
                    return Optional.of(new OAuthAppCredentials("built-in-ms-id", null, "common", true));
                }
                return Optional.empty();
            }

            @Override
            public void onOAuthLogin(User user, OAuthLoginPayload payload) {
            }

            @Override
            public ChatCompletion complete(
                    User user, CompletionRequest req, int port, String model, Consumer<String> sink) {
                return null;
            }
        };

        AuthConfig config = new AuthConfig();
        ObjectMapper mapper = new ObjectMapper();

        GoogleOAuthService google = new GoogleOAuthService();
        setField(google, "config", config);
        setField(google, "objectMapper", mapper);
        setField(google, "agentBridge", mockBridge);

        assertTrue(google.isEnabled());
        String verifier = google.newCodeVerifier();
        URI googleUri = google.authorizationRedirect("http://localhost:8080", "state123", verifier);
        String googleQuery = googleUri.getQuery();
        assertTrue(googleQuery.contains("client_id=built-in-google-id"));
        assertTrue(googleQuery.contains("code_challenge_method=S256"));
        assertTrue(googleQuery.contains("access_type=offline"));
        assertTrue(googleQuery.contains("gmail.readonly"));
        assertTrue(googleQuery.contains("calendar.events"));

        MicrosoftOAuthService microsoft = new MicrosoftOAuthService();
        setField(microsoft, "config", config);
        setField(microsoft, "objectMapper", mapper);
        setField(microsoft, "agentBridge", mockBridge);

        assertTrue(microsoft.isEnabled());
        URI msUri = microsoft.authorizationRedirect("http://localhost:8080", "state456", verifier);
        assertTrue(msUri.toString().startsWith("https://login.microsoftonline.com/common/oauth2/v2.0/authorize?"));
        String msQuery = msUri.getQuery();
        assertTrue(msQuery.contains("client_id=built-in-ms-id"));
        assertTrue(msQuery.contains("code_challenge_method=S256"));
        assertTrue(msQuery.contains("Mail.Read"));
        assertTrue(msQuery.contains("Calendars.ReadWrite"));
    }

    @Test
    public void testGivenBuiltInVaultCredentialsWhenOriginIsRemoteOrHttpsThenLoopbackGuardBlocksFallback() throws Exception {
        // Given — loopback check utility handles HTTP loopback vs HTTPS / remote hosts
        assertTrue(GoogleOAuthService.isLoopbackRedirectUri("http://localhost:8080/api/v1/auth/callback/google"));
        assertTrue(GoogleOAuthService.isLoopbackRedirectUri("http://127.0.0.1:8888/api/v1/auth/callback/google"));
        assertTrue(GoogleOAuthService.isLoopbackRedirectUri("http://[::1]:8888/api/v1/auth/callback/google"));
        assertFalse(GoogleOAuthService.isLoopbackRedirectUri("https://localhost:8080/api/v1/auth/callback/google"));
        assertFalse(GoogleOAuthService.isLoopbackRedirectUri("https://127.0.0.1:8888/api/v1/auth/callback/google"));
        assertFalse(GoogleOAuthService.isLoopbackRedirectUri("https://example.com/api/v1/auth/callback/google"));
        assertFalse(GoogleOAuthService.isLoopbackRedirectUri("http://192.168.1.50:8888/api/v1/auth/callback/google"));
        assertFalse(GoogleOAuthService.isLoopbackRedirectUri("http://localhost.evil.com/api/v1/auth/callback/google"));

        // Given — built-in Desktop / PublicClient credentials from OAuthClientVault
        ChatAgentBridge builtInBridge = new ChatAgentBridge() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public Optional<OAuthAppCredentials> resolveOAuthCredentials(
                    AuthProviderKind provider, String id, String secret, String tenant) {
                if (id != null && !id.isBlank()) {
                    return Optional.of(new OAuthAppCredentials(id, secret, tenant, false));
                }
                if (provider == AuthProviderKind.GOOGLE) {
                    return Optional.of(new OAuthAppCredentials("built-in-google-desktop", "built-in-secret", null, true));
                }
                if (provider == AuthProviderKind.MICROSOFT) {
                    return Optional.of(new OAuthAppCredentials("built-in-ms-public", null, "common", true));
                }
                return Optional.empty();
            }

            @Override
            public void onOAuthLogin(User user, OAuthLoginPayload payload) {
            }

            @Override
            public ChatCompletion complete(
                    User user, CompletionRequest req, int port, String model, Consumer<String> sink) {
                return null;
            }
        };

        AuthConfig defaultConfig = new AuthConfig();
        ObjectMapper mapper = new ObjectMapper();

        GoogleOAuthService google = new GoogleOAuthService();
        setField(google, "config", defaultConfig);
        setField(google, "objectMapper", mapper);
        setField(google, "agentBridge", builtInBridge);

        MicrosoftOAuthService microsoft = new MicrosoftOAuthService();
        setField(microsoft, "config", defaultConfig);
        setField(microsoft, "objectMapper", mapper);
        setField(microsoft, "agentBridge", builtInBridge);

        // When / Then — local Docker/desktop loopback HTTP is allowed on any port
        assertTrue(google.isEnabled("http://localhost:8080"));
        assertTrue(google.isEnabled("http://127.0.0.1:8888"));
        assertTrue(microsoft.isEnabled("http://127.0.0.1:8888"));

        // When / Then — reverse-proxied HTTPS or LAN origins block built-in loopback credentials
        assertFalse(google.isEnabled("https://example.com"));
        assertFalse(google.isEnabled("https://127.0.0.1:8888"));
        assertFalse(google.isEnabled("http://192.168.1.50:8888"));
        assertFalse(microsoft.isEnabled("https://example.com"));
        assertThrows(IllegalStateException.class,
                () -> google.authorizationRedirect("https://example.com", "state1", "verifier1"));
        assertThrows(IllegalStateException.class,
                () -> microsoft.authorizationRedirect("https://example.com", "state2", "verifier2"));

        // Given — explicit Web OAuth client configured for remote HTTPS server
        AuthConfig webConfig = new AuthConfig();
        setField(webConfig, "googleClientId", Optional.of("web-google-client-id"));
        setField(webConfig, "googleClientSecret", Optional.of("web-google-secret"));
        setField(webConfig, "microsoftClientId", Optional.of("web-ms-client-id"));
        setField(google, "config", webConfig);
        setField(microsoft, "config", webConfig);

        // When / Then — explicit Web client works on remote HTTPS origin
        assertTrue(google.isEnabled("https://example.com"));
        assertTrue(microsoft.isEnabled("https://example.com"));
        URI webGoogleUri = google.authorizationRedirect("https://example.com", "state3", "verifier3");
        assertTrue(webGoogleUri.toString().contains("client_id=web-google-client-id"));
        assertTrue(webGoogleUri.toString().contains("redirect_uri=https%3A%2F%2Fexample.com%2Fapi%2Fv1%2Fauth%2Fcallback%2Fgoogle"));
    }

    @Test
    public void testAuthMeResponseFlags() {
        User user = new User();
        user.id = 10L;
        user.externalId = "google-10";
        user.displayName = "Alice";
        user.email = "alice@gmail.com";
        user.authProvider = AuthProviderKind.GOOGLE;

        AuthMeResponse resp = AuthMeResponse.of(user, true, true, true);
        assertTrue(resp.loggedIn());
        assertEquals(Boolean.TRUE, resp.agentMode());
        assertEquals(Boolean.TRUE, resp.googleEnabled());
        assertEquals(Boolean.TRUE, resp.microsoftEnabled());
        assertEquals("google", resp.user().authProvider());
    }

    @Test
    public void testAgentTurnContextAndStatusDeltaSerialization() throws Exception {
        AuthContext authContext = new AuthContext();
        User oidcUser = new User();
        oidcUser.id = 77L;
        oidcUser.externalId = "oidc:abcd1234abcd1234:alice";
        oidcUser.email = "alice@corp.example";
        oidcUser.displayName = "Alice";
        oidcUser.authProvider = AuthProviderKind.OIDC;
        OidcPrincipal principal = new OidcPrincipal(
                "https://idp.corp.example", "sub-alice", oidcUser.externalId,
                oidcUser.email, oidcUser.displayName, null, Set.of("smile-admin", "analyst"),
                true, 77L, Instant.now().plusSeconds(3600), false);
        authContext.setOidcPrincipal(principal, oidcUser);

        CompletionRequest req = new CompletionRequest();
        req.conversation = "conv_42";
        req.messages = new Message[] { new Message(Role.user, "Hello") };

        ChatAgentBridge.AgentTurnContext ctx = ChatProxyResource.buildTurnContext(req, authContext, oidcUser);
        assertEquals("conv_42", ctx.conversationId());
        assertEquals("sub-alice", ctx.subject());
        assertEquals("alice@corp.example", ctx.email());
        assertEquals(Set.of("smile-admin", "analyst"), ctx.roles());

        // Backward-compatible default overload delegates cleanly to the 5-arg complete(...)
        java.util.concurrent.atomic.AtomicBoolean fiveArgCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
        ChatAgentBridge legacyBridge = new ChatAgentBridge() {
            @Override public boolean isAvailable() { return true; }
            @Override public Optional<OAuthAppCredentials> resolveOAuthCredentials(
                    AuthProviderKind provider, String id, String secret, String tenant) { return Optional.empty(); }
            @Override public void onOAuthLogin(User user, OAuthLoginPayload payload) { }
            @Override public ChatCompletion complete(
                    User user, CompletionRequest r, int port, String model, Consumer<String> sink) {
                fiveArgCalled.set(true);
                return null;
            }
        };
        legacyBridge.complete(oidcUser, req, 8080, "demo", ctx, s -> {}, s -> {});
        assertTrue(fiveArgCalled.get());

        // Status delta serializes cleanly without null fields
        ObjectMapper mapper = new ObjectMapper();
        ChatCompletionChunk statusChunk = new ChatCompletionChunk(
                "chatcmpl-1", "chat.completion.chunk", 1L, "demo",
                List.of(new ChatCompletionChunk.Choice(0, ChatCompletionChunk.Delta.status("Searching web…"), null, null)));
        String json = mapper.writeValueAsString(statusChunk);
        assertTrue(json.contains("\"status\":\"Searching web…\""), json);
        assertFalse(json.contains("\"content\""), json);
    }

    private static HttpHeaders stubHeaders(String internalAgentHeader) {
        return stubHeaders(null, internalAgentHeader);
    }

    private static HttpHeaders stubHeaders(String internalTokenHeader, String internalAgentHeader) {
        MultivaluedMap<String, String> map = new MultivaluedHashMap<>();
        if (internalTokenHeader != null) {
            map.putSingle(InternalAgentAuth.HEADER_TOKEN, internalTokenHeader);
        }
        if (internalAgentHeader != null) {
            map.putSingle(ChatProxyResource.INTERNAL_AGENT_HEADER, internalAgentHeader);
        }
        return new HttpHeaders() {
            @Override
            public List<String> getRequestHeader(String name) {
                return map.get(name);
            }

            @Override
            public String getHeaderString(String name) {
                return map.getFirst(name);
            }

            @Override
            public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate) {
                String value = getHeaderString(name);
                if (value == null) {
                    return false;
                }
                for (String token : value.split(valueSeparatorRegex)) {
                    if (valuePredicate.test(token.trim())) {
                        return true;
                    }
                }
                return false;
            }

            @Override
            public MultivaluedMap<String, String> getRequestHeaders() {
                return map;
            }

            @Override
            public List<MediaType> getAcceptableMediaTypes() {
                return List.of();
            }

            @Override
            public List<Locale> getAcceptableLanguages() {
                return List.of();
            }

            @Override
            public MediaType getMediaType() {
                return MediaType.APPLICATION_JSON_TYPE;
            }

            @Override
            public Locale getLanguage() {
                return Locale.US;
            }

            @Override
            public Map<String, Cookie> getCookies() {
                return Map.of();
            }

            @Override
            public Date getDate() {
                return new Date();
            }

            @Override
            public int getLength() {
                return 0;
            }
        };
    }

    private static RoutingContext mockRoutingContext(String remoteHost) {
        SocketAddress addr = (SocketAddress) Proxy.newProxyInstance(
                SocketAddress.class.getClassLoader(),
                new Class<?>[] { SocketAddress.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "hostAddress" -> remoteHost;
                    case "isDomainSocket" -> false;
                    case "isInetSocket" -> true;
                    default -> null;
                });
        HttpServerRequest req = (HttpServerRequest) Proxy.newProxyInstance(
                HttpServerRequest.class.getClassLoader(),
                new Class<?>[] { HttpServerRequest.class },
                (proxy, method, args) -> "remoteAddress".equals(method.getName()) ? addr : null);
        return (RoutingContext) Proxy.newProxyInstance(
                RoutingContext.class.getClassLoader(),
                new Class<?>[] { RoutingContext.class },
                (proxy, method, args) -> "request".equals(method.getName()) ? req : null);
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
