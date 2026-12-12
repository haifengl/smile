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
package smile.studio;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ioa.agent.calendar.CalendarConfig;
import ioa.agent.calendar.CalendarServices;
import ioa.agent.email.EmailConfig;
import ioa.agent.email.EmailServices;
import ioa.agent.email.OAuthClientVault;
import ioa.agent.email.OAuthFlow;
import ioa.agent.email.SharedSecrets;
import ioa.agent.identity.EnterpriseEntitlement;
import photos.sluice.secrets.SecretStore;

import java.util.Locale;
import java.util.ResourceBundle;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for UOW-EMAIL-5 in SMILE Studio: {@link EmailOAuthFlow} PKCE
 * loopback authorization, CSRF state validation, and {@link SharedSecrets} +
 * {@link EmailConfig} integration.
 */
class EmailOAuthAndSettingsTest {

    @TempDir
    Path tempDir;

    private HttpServer providerServer;
    private String providerBaseUrl;

    @BeforeEach
    void setUp() throws Exception {
        providerServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        providerServer.start();
        providerBaseUrl = "http://127.0.0.1:" + providerServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        EnterpriseEntitlement.setTestOverride(null);
        if (providerServer != null) {
            providerServer.stop(0);
        }
        System.clearProperty("ioa.email.config");
        System.clearProperty("ioa.calendar.config");
    }

    private SecretStore newTestSecretStore() {
        return SecretStore.forApplication("SmileStudioEmailTest")
                .inNamespace("ai.smile.studio.email.test")
                .onOperatingSystem("none")
                .withCredentialFilesIn(tempDir.resolve("credentials"))
                .open();
    }

    @Test
    void pkceLoopbackFlowExchangesCodeAndVerifierForRefreshToken() throws Exception {
        EnterpriseEntitlement.setTestOverride(() -> true);
        AtomicReference<String> tokenFormReceived = new AtomicReference<>();

        providerServer.createContext("/oauth2/v2.0/token", ex -> {
            tokenFormReceived.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] json = """
                    {"access_token":"ya29.access-1","refresh_token":"1//refresh-token-pkce-999","expires_in":3600}
                    """.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, json.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(json);
            }
        });

        EmailConfig.AccountSpec account = EmailConfig.AccountSpec.gmail(
                "user@gmail.com", "Personal Gmail", "test-google-client-id");
        HttpClient httpClient = HttpClient.newHttpClient();

        EmailOAuthFlow.OAuthResult result = EmailOAuthFlow.authorizePkceLoopback(
                account,
                null,
                providerBaseUrl + "/oauth2/v2/auth",
                providerBaseUrl + "/oauth2/v2.0/token",
                authUri -> {
                    // Simulate browser redirect back to the loopback listener with code and matching state
                    Map<String, String> params = parseQuery(authUri.getRawQuery());
                    assertEquals("code", params.get("response_type"));
                    assertEquals("test-google-client-id", params.get("client_id"));
                    assertEquals("S256", params.get("code_challenge_method"));
                    assertEquals("offline", params.get("access_type"));
                    assertEquals("select_account consent", params.get("prompt"));
                    assertNotNull(params.get("code_challenge"));
                    String redirectUri = params.get("redirect_uri");
                    String state = params.get("state");

                    Thread.ofVirtual().start(() -> {
                        try {
                            URI callback = URI.create(redirectUri + "?code=auth-code-777&state=" + state);
                            httpClient.send(
                                    HttpRequest.newBuilder(callback).GET().build(),
                                    HttpResponse.BodyHandlers.ofString()
                            );
                        } catch (Exception ignored) {
                        }
                    });
                },
                httpClient,
                Duration.ofSeconds(10)
        );

        assertEquals("1//refresh-token-pkce-999", result.refreshToken());
        assertEquals("ya29.access-1", result.accessToken());
        assertNotNull(tokenFormReceived.get());
        assertTrue(tokenFormReceived.get().contains("grant_type=authorization_code"));
        assertTrue(tokenFormReceived.get().contains("code=auth-code-777"));
        assertTrue(tokenFormReceived.get().contains("code_verifier="));
    }

    @Test
    void pkceLoopbackFlowRejectsMismatchedStateParameter() {
        EnterpriseEntitlement.setTestOverride(() -> true);
        EmailConfig.AccountSpec account = EmailConfig.AccountSpec.msGraph(
                "user@outlook.com", "Work Outlook", "ms-client-id", "common");
        HttpClient httpClient = HttpClient.newHttpClient();

        ExecutionException ex = assertThrows(ExecutionException.class, () ->
                EmailOAuthFlow.authorizePkceLoopback(
                        account,
                        null,
                        providerBaseUrl + "/authorize",
                        providerBaseUrl + "/token",
                        authUri -> {
                            Map<String, String> params = parseQuery(authUri.getRawQuery());
                            assertEquals("login", params.get("prompt"));
                            assertEquals("user@outlook.com", params.get("login_hint"));
                            String redirectUri = params.get("redirect_uri");
                            Thread.ofVirtual().start(() -> {
                                try {
                                    URI callback = URI.create(redirectUri + "?code=auth-code-777&state=forged-state");
                                    httpClient.send(
                                            HttpRequest.newBuilder(callback).GET().build(),
                                            HttpResponse.BodyHandlers.ofString()
                                    );
                                } catch (Exception ignored) {
                                }
                            });
                        },
                        httpClient,
                        Duration.ofSeconds(5)
                ));
        assertInstanceOf(SecurityException.class, ex.getCause());
    }

    @Test
    void savesAndResolvesEmailAccountSecretsInStudioSecretStore() {
        EnterpriseEntitlement.setTestOverride(() -> true);
        Path emailConfigPath = tempDir.resolve("conf").resolve("email.json");
        System.setProperty("ioa.email.config", emailConfigPath.toString());
        SecretStore secrets = newTestSecretStore();

        EmailConfig.AccountSpec spec = EmailConfig.AccountSpec.msGraph(
                "alice@hotmail.com", "Personal Hotmail", "ms-cid", "common");
        EmailConfig cfg = EmailConfig.empty().withUpsertedAccount(spec);
        cfg.save(emailConfigPath);

        assertTrue(SharedSecrets.saveEmailSecret(secrets, "alice@hotmail.com", "ms-refresh-token-secret"));
        assertEquals(
                Optional.of("ms-refresh-token-secret"),
                SharedSecrets.resolveEmailSecret(secrets, "alice@hotmail.com")
        );

        EmailServices services = new EmailServices();
        services.reload(EmailConfig.load(emailConfigPath), secrets);
        assertTrue(services.client("alice@hotmail.com").isPresent());
        assertEquals(EmailConfig.Provider.MSGRAPH, services.client("alice@hotmail.com").get().account().provider());
        assertEquals("Personal Hotmail", services.client("alice@hotmail.com").get().account().description());

        SharedSecrets.deleteEmailSecret(secrets, "alice@hotmail.com");
        assertTrue(SharedSecrets.resolveEmailSecret(secrets, "alice@hotmail.com").isEmpty());

        // Regression test: account IDs with dots/@ save without IllegalArgumentException
        try {
            assertTrue(SharedSecrets.saveEmailSecret(secrets, "user.name@example.com", "dot-secret-token"));
            assertEquals(
                    Optional.of("dot-secret-token"),
                    SharedSecrets.resolveEmailSecret(secrets, "user.name@example.com")
            );
        } finally {
            SharedSecrets.deleteEmailSecret(secrets, "user.name@example.com");
        }
    }

    @Test
    void calendarConfigReusesEmailSecretsAndAllFiveLocaleBundlesContainCalendarKeys() throws Exception {
        assertTrue(OAuthFlow.GOOGLE_SCOPES.contains("calendar.events"));
        assertTrue(OAuthFlow.GOOGLE_SCOPES.contains("openid email profile"));
        assertTrue(OAuthFlow.MS_SCOPES.contains("Calendars.ReadWrite"));

        // Verify Studio's packaged oauth.pub key share unlocks OAuthClientVault
        byte[] studioShare = OAuthClientVault.loadStudioKeyShare();
        assertNotNull(studioShare);
        assertTrue(studioShare.length >= 16);
        assertTrue(OAuthClientVault.resolve(EmailConfig.Provider.GMAIL, null, null, null).builtIn());
        assertTrue(OAuthClientVault.resolve(EmailConfig.Provider.MSGRAPH, null, null, null).builtIn());

        Path emailPath = tempDir.resolve("conf").resolve("email.json");
        Path calPath = tempDir.resolve("conf").resolve("calendar.json");
        System.setProperty("ioa.email.config", emailPath.toString());
        System.setProperty("ioa.calendar.config", calPath.toString());
        SecretStore secrets = newTestSecretStore();

        OAuthFlow.OAuthLoginResult oneClickLogin = new OAuthFlow.OAuthLoginResult(
                EmailConfig.Provider.GMAIL,
                "alice@gmail.com",
                "Alice Smith",
                "shared-google-refresh-token",
                "ya29.acc",
                null,
                null
        );
        OAuthFlow.ProvisionedAccounts provisioned = OAuthFlow.provisionAccounts(
                oneClickLogin, EmailConfig.empty(), CalendarConfig.empty(), secrets);
        try {
            EmailConfig emailCfg = provisioned.emailConfig();
            CalendarConfig calCfg = provisioned.calendarConfig();
            emailCfg.save(emailPath);
            calCfg.save(calPath);

            assertEquals(
                    Optional.of("shared-google-refresh-token"),
                    SharedSecrets.resolveCalendarSecret(secrets, "alice@gmail.com", true)
            );

            CalendarServices calServices = new CalendarServices();
            calServices.setEmailConfigSupplier(() -> emailCfg);
            calServices.reload(CalendarConfig.load(calPath), secrets);
            assertTrue(calServices.client("alice@gmail.com").isPresent());
            assertNull(calServices.client("alice@gmail.com").get().account().effectiveClientId(emailCfg));
        } finally {
            SharedSecrets.deleteEmailSecret(secrets, "alice@gmail.com");
        }

        // Verify all 5 locale resource bundles have the new Calendar & 1-click Login keys
        Locale[] locales = {
                Locale.US,
                Locale.SIMPLIFIED_CHINESE,
                Locale.JAPAN,
                Locale.FRANCE,
                Locale.of("es", "ES")
        };
        String[] keys = {
                "TabCalendarAccounts",
                "CalendarAccount",
                "CalendarAdd",
                "CalendarRemove",
                "CalendarDefault",
                "CalendarEnabled",
                "CalendarAccountId",
                "CalendarProvider",
                "CalendarId",
                "CalendarDescription",
                "CalendarPollInterval",
                "CalendarUseEmailAccount",
                "CalendarSecret",
                "CalendarTestConnection",
                "CalendarTestSuccess",
                "CalendarTestFailure",
                "OAuthLoginWithGoogle",
                "OAuthLoginWithMicrosoft"
        };
        for (Locale locale : locales) {
            ResourceBundle rb = ResourceBundle.getBundle(SettingsDialog.class.getName(), locale);
            for (String key : keys) {
                assertFalse(rb.getString(key).isBlank(), "Missing or blank key " + key + " for locale " + locale);
            }
        }
    }

    @Test
    void givenEmailFormState_whenResolveOAuthLoginHint_thenHintsOnlyNewOrUnauthenticatedAccount() {
        // Given/When/Then: new "+ Add" draft with typed email hints that new email
        assertEquals(
                "sales.demo@example.com",
                SettingsDialog.resolveOAuthLoginHint("", "sales.demo@example.com", "", false));

        // New "+ Add" draft with blank email or already-configured email sends no hint (forces clean picker)
        assertNull(SettingsDialog.resolveOAuthLoginHint("", "", "", false));
        assertNull(SettingsDialog.resolveOAuthLoginHint("", "primary.demo@example.com", "", true));

        // Already-authenticated account sends no hint so clicking Login adds a second account cleanly
        assertNull(SettingsDialog.resolveOAuthLoginHint("primary.demo@example.com", "primary.demo@example.com", "M.refresh-1", true));

        // Existing tokenless account hints that account so the user can finish authorizing it
        assertEquals(
                "sales.demo@example.com",
                SettingsDialog.resolveOAuthLoginHint("sales.demo@example.com", "sales.demo@example.com", "", true));
    }

    @Test
    void givenSecondaryAccountSecrets_whenSyncAccountSecret_thenPreservesRotatedAndLongTokensWithoutWiping() {
        SecretStore secrets = newTestSecretStore();
        String account = "sales.secondary@example.com";
        String rotatedLongToken = "0.AXEA_" + "X".repeat(1300) + "_ROTATED";
        try {
            // 1. Background rotation wrote a newer >1024-char token while Settings was open:
            // unchanged pending==initial must NOT overwrite it with the stale token.
            assertTrue(SharedSecrets.saveEmailSecret(secrets, account, rotatedLongToken));
            assertTrue(SettingsDialog.syncAccountSecret(secrets, account, "M.stale-token", "M.stale-token", true));
            assertEquals(Optional.of(rotatedLongToken), SharedSecrets.resolveEmailSecret(secrets, account));

            // 2. Unloaded secret (pending="", initial="") must NOT wipe an existing stored secret.
            assertTrue(SettingsDialog.syncAccountSecret(secrets, account, "", "", true));
            assertEquals(Optional.of(rotatedLongToken), SharedSecrets.resolveEmailSecret(secrets, account));

            // 3. Explicit user edit saves the new value (even >1024 chars).
            String newLongToken = "0.AXEA_" + "Y".repeat(1400) + "_NEW";
            assertTrue(SettingsDialog.syncAccountSecret(secrets, account, newLongToken, "M.stale-token", true));
            assertEquals(Optional.of(newLongToken), SharedSecrets.resolveEmailSecret(secrets, account));

            // 4. Explicit user clear (pending="", initial!="") deletes the secret.
            assertTrue(SettingsDialog.syncAccountSecret(secrets, account, "", newLongToken, true));
            assertTrue(SharedSecrets.resolveEmailSecret(secrets, account).isEmpty());
        } finally {
            SharedSecrets.deleteEmailSecret(secrets, account);
        }
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return map;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                map.put(k, v);
            }
        }
        return map;
    }
}
