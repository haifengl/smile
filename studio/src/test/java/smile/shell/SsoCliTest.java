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
package smile.shell;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ioa.agent.email.SharedSecrets;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.oidc.OidcDiscovery;
import ioa.agent.identity.oidc.OidcTokenManager;
import ioa.agent.identity.oidc.SsoConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import photos.sluice.secrets.SecretStore;
import picocli.CommandLine;
import smile.Main;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and integration tests for Phase 1 Unit U9: {@link Sso} ({@code smile sso})
 * CLI subcommands ({@code login}, {@code status}, {@code test}, {@code logout}),
 * {@link Main} routing, and fail-closed commercial entitlement gating.
 */
class SsoCliTest {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    @AfterEach
    void tearDown() {
        EnterpriseEntitlement.setTestOverride(null);
    }

    @Test
    void mainRoutesSsoHelpCleanly() {
        assertDoesNotThrow(() -> Main.main(new String[]{"sso", "--help"}));
    }

    @Test
    void ssoCliFailsClosedWhenUnlicensedAndCompletesDeviceLoginStatusTestAndLogout(@TempDir Path tempDir)
            throws Exception {
        // Given: an embedded mock OIDC IdP with discovery, JWKS, device_authorization, and token endpoints
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair keyPair = kpg.generateKeyPair();

        HttpServer idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = idp.getAddress().getPort();
        String issuer = "http://127.0.0.1:" + port + "/idp";
        String clientId = "smile-cli-client";

        idp.createContext("/idp/.well-known/openid-configuration", ex -> sendJson(ex, 200,
                MAPPER.writeValueAsString(Map.of(
                        "issuer", issuer,
                        "authorization_endpoint", issuer + "/authorize",
                        "token_endpoint", issuer + "/token",
                        "device_authorization_endpoint", issuer + "/device",
                        "jwks_uri", issuer + "/jwks"
                ))));
        idp.createContext("/idp/jwks", ex -> sendJson(ex, 200, buildJwksJson("k1", (RSAPublicKey) keyPair.getPublic())));
        idp.createContext("/idp/device", ex -> sendJson(ex, 200, MAPPER.writeValueAsString(Map.of(
                "device_code", "dev-code-123",
                "user_code", "ABCD-1234",
                "verification_uri", issuer + "/verify",
                "expires_in", 300,
                "interval", 1
        ))));
        idp.createContext("/idp/token", ex -> {
            long now = Instant.now().getEpochSecond();
            String idToken;
            try {
                idToken = signIdToken(keyPair.getPrivate(), "k1", issuer, clientId, "alice-sub", "alice@acme.example", now + 3600);
            } catch (Exception e) {
                throw new IOException(e);
            }
            sendJson(ex, 200, MAPPER.writeValueAsString(Map.of(
                    "access_token", "cli-access-token-1",
                    "refresh_token", "cli-refresh-token-1",
                    "id_token", idToken,
                    "expires_in", 3600,
                    "scope", SsoConfig.DEFAULT_SCOPES
            )));
        });
        idp.start();

        try {
            SecretStore secrets = SharedSecrets.storeForDirectory(tempDir.resolve("creds"));
            SsoConfig.OidcProfile profile = new SsoConfig.OidcProfile(
                    "corp-okta", "Corp Okta", issuer, clientId,
                    SsoConfig.DEFAULT_SCOPES, null, null,
                    SsoConfig.AuthMode.INTERACTIVE_PKCE, SsoConfig.TokenType.ACCESS_TOKEN,
                    "127.0.0.1", 0, "/callback", null, true,
                    null, null, null, null, null, null, null
            );
            SsoConfig cfg = new SsoConfig("corp-okta", List.of(profile));
            OidcTokenManager manager = new OidcTokenManager(cfg, secrets, tempDir.resolve("locks"));

            // 1. Unlicensed login & test fail closed with exit code 1
            EnterpriseEntitlement.setTestOverride(() -> false);
            CliRun unlicensedLogin = runCli(manager, secrets, "login", "corp-okta", "--device");
            assertEquals(1, unlicensedLogin.exitCode());
            assertTrue(unlicensedLogin.err().toLowerCase().contains("commercial"));

            CliRun unlicensedTest = runCli(manager, secrets, "test", "corp-okta");
            assertEquals(1, unlicensedTest.exitCode());
            assertTrue(unlicensedTest.err().toLowerCase().contains("commercial"));

            // 2. Licensed device-code login succeeds and persists session
            EnterpriseEntitlement.setTestOverride(() -> true);
            CliRun statusBefore = runCli(manager, secrets, "status");
            assertEquals(0, statusBefore.exitCode());
            assertTrue(statusBefore.out().contains("NOT SIGNED IN"));

            CliRun loginRun = runCli(manager, secrets, "login", "corp-okta", "--device", "--timeout", "15");
            assertEquals(0, loginRun.exitCode(), "Unexpected login stderr: " + loginRun.err());
            assertTrue(loginRun.out().contains("ABCD-1234"));
            assertTrue(loginRun.out().contains("alice@acme.example"));

            // 3. Status reports ACTIVE session
            CliRun statusAfter = runCli(manager, secrets, "status", "corp-okta");
            assertEquals(0, statusAfter.exitCode());
            assertTrue(statusAfter.out().contains("ACTIVE"));
            assertTrue(statusAfter.out().contains("alice@acme.example"));

            // 4. Test verifies discovery and token availability
            CliRun testRun = runCli(manager, secrets, "test", "corp-okta");
            assertEquals(0, testRun.exitCode(), "Unexpected test stderr: " + testRun.err());
            assertTrue(testRun.out().contains("Discovery OK"));
            assertTrue(testRun.out().contains("Token OK"));

            // 5. Logout clears session
            CliRun logoutRun = runCli(manager, secrets, "logout", "corp-okta");
            assertEquals(0, logoutRun.exitCode());
            assertTrue(manager.sessionStatus("corp-okta").isEmpty());

            CliRun statusLoggedOut = runCli(manager, secrets, "status", "corp-okta");
            assertEquals(0, statusLoggedOut.exitCode());
            assertTrue(statusLoggedOut.out().contains("NOT SIGNED IN"));

            // 6. Client Credentials profile acquires token directly in `smile sso test` without prior interactive login
            SharedSecrets.saveSsoClientSecret(secrets, "m2m-bot", "m2m-secret-xyz");
            SsoConfig.OidcProfile m2mProfile = new SsoConfig.OidcProfile(
                    "m2m-bot", "M2M Bot", issuer, "m2m-client-id",
                    "serve.infer", null, null,
                    SsoConfig.AuthMode.CLIENT_CREDENTIALS, SsoConfig.TokenType.ACCESS_TOKEN,
                    "127.0.0.1", 0, "/callback", null, true,
                    null, null, null, null, null, null, null
            );
            OidcTokenManager m2mManager = new OidcTokenManager(
                    new SsoConfig("m2m-bot", List.of(m2mProfile)),
                    secrets,
                    tempDir.resolve("m2m-locks")
            );
            assertTrue(m2mManager.sessionStatus("m2m-bot").isEmpty());
            CliRun m2mTest = runCli(m2mManager, secrets, "test", "m2m-bot");
            assertEquals(0, m2mTest.exitCode(), "Unexpected m2m test stderr: " + m2mTest.err());
            assertTrue(m2mTest.out().contains("Discovery OK"));
            assertTrue(m2mTest.out().contains("Token OK"));
        } finally {
            idp.stop(0);
        }
    }

    private record CliRun(int exitCode, String out, String err) { }

    private static CliRun runCli(OidcTokenManager manager, SecretStore secrets, String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Sso cmd = new Sso(
                manager,
                secrets,
                new OidcDiscovery(),
                null,
                new PrintStream(outBuf, true, StandardCharsets.UTF_8),
                new PrintStream(errBuf, true, StandardCharsets.UTF_8)
        );
        int code = new CommandLine(cmd).execute(args);
        return new CliRun(
                code,
                outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8)
        );
    }

    private static String signIdToken(
            PrivateKey privateKey,
            String kid,
            String issuer,
            String audience,
            String subject,
            String email,
            long expEpochSec
    ) throws Exception {
        String headerJson = MAPPER.writeValueAsString(Map.of("alg", "RS256", "typ", "JWT", "kid", kid));
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("sub", subject);
        claims.put("aud", audience);
        claims.put("email", email);
        claims.put("iat", Instant.now().getEpochSecond());
        claims.put("exp", expEpochSec);
        String payloadJson = MAPPER.writeValueAsString(claims);
        String signingInput = B64_URL.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8))
                + "." + B64_URL.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(privateKey);
        sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + B64_URL.encodeToString(sig.sign());
    }

    private static String buildJwksJson(String kid, RSAPublicKey pub) {
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "RSA");
        jwk.put("use", "sig");
        jwk.put("alg", "RS256");
        jwk.put("kid", kid);
        jwk.put("n", B64_URL.encodeToString(unsignedBytes(pub.getModulus())));
        jwk.put("e", B64_URL.encodeToString(unsignedBytes(pub.getPublicExponent())));
        return MAPPER.writeValueAsString(Map.of("keys", List.of(jwk)));
    }

    private static byte[] unsignedBytes(BigInteger bi) {
        byte[] raw = bi.toByteArray();
        if (raw.length > 1 && raw[0] == 0) {
            byte[] stripped = new byte[raw.length - 1];
            System.arraycopy(raw, 1, stripped, 0, stripped.length);
            return stripped;
        }
        return raw;
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }
}
