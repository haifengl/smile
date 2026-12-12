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

import java.awt.GraphicsEnvironment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.prefs.Preferences;
import javax.swing.SwingUtilities;
import ioa.agent.email.EmailConfig;
import ioa.agent.email.SharedSecrets;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.oidc.OidcTokenManager;
import ioa.agent.identity.oidc.SsoConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import photos.sluice.secrets.SecretStore;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Phase 1 Unit U8: license-gated {@link SettingsDialog} Enterprise SSO
 * and BYOA OAuth panels, zero-secret JSON persistence, and 5-locale resource bundle parity.
 */
class EnterpriseSsoAndByoaSettingsTest {
    private static final List<Locale> LOCALES = List.of(
            Locale.US,
            Locale.SIMPLIFIED_CHINESE,
            Locale.JAPAN,
            Locale.FRANCE,
            Locale.of("es", "ES")
    );

    @AfterEach
    void restoreSystemProperties() {
        EnterpriseEntitlement.setTestOverride(null);
        System.clearProperty("ioa.sso.config");
        System.clearProperty("ioa.llm.config");
        System.clearProperty("ioa.email.config");
        System.clearProperty("ioa.calendar.config");
        System.clearProperty("smile.studio.config");
        OidcTokenManager.getInstance().reload(SsoConfig.empty(), SharedSecrets.store());
    }

    @Test
    void settingsDialogResourceBundlesHaveExactKeyParityAcrossAllFiveLocales() {
        // Given: the base SettingsDialog.properties bundle
        ResourceBundle base = ResourceBundle.getBundle(SettingsDialog.class.getName(), Locale.ROOT);
        Set<String> baseKeys = new HashSet<>(Collections.list(base.getKeys()));
        assertTrue(baseKeys.contains("TabEnterpriseSso"));
        assertTrue(baseKeys.contains("SsoAudience"));
        assertTrue(baseKeys.contains("SsoResource"));
        assertTrue(baseKeys.contains("ByoaToggleCollapsed"));
        assertTrue(baseKeys.contains("ByoaLicenseCallout"));
        assertTrue(baseKeys.contains("SsoReauthTitle"));

        // When / Then: every locale bundle defines every key with a non-blank value and no missing entries
        for (Locale locale : LOCALES) {
            ResourceBundle localized = ResourceBundle.getBundle(SettingsDialog.class.getName(), locale);
            for (String key : baseKeys) {
                assertTrue(localized.containsKey(key),
                        "SettingsDialog (" + locale + ") missing key: " + key);
                assertFalse(localized.getString(key).isBlank(),
                        "SettingsDialog (" + locale + ") blank value for key: " + key);
            }
        }
    }

    @Test
    void settingsDialogGatesSsoAndByoaPanelsAndPersistsZeroSecretsInJson(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "Swing dialog test requires display");

        // Given: isolated config files and SecretStore
        Path ssoPath = tempDir.resolve("sso.json");
        Path llmPath = tempDir.resolve("llm.json");
        Path emailPath = tempDir.resolve("email.json");
        Path calPath = tempDir.resolve("calendar.json");
        Path studioPath = tempDir.resolve("studio.json");
        System.setProperty("ioa.sso.config", ssoPath.toString());
        System.setProperty("ioa.llm.config", llmPath.toString());
        System.setProperty("ioa.email.config", emailPath.toString());
        System.setProperty("ioa.calendar.config", calPath.toString());
        System.setProperty("smile.studio.config", studioPath.toString());

        SecretStore secrets = SharedSecrets.storeForDirectory(tempDir.resolve("creds"));
        Preferences prefs = Preferences.userNodeForPackage(EnterpriseSsoAndByoaSettingsTest.class)
                .node("test-" + System.nanoTime());
        AtomicBoolean entitled = new AtomicBoolean(false);
        EnterpriseEntitlement.setTestOverride(entitled::get);

        AtomicReference<SettingsDialog> dialogRef = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> {
                SettingsDialog dlg = new SettingsDialog(null, prefs, secrets, entitled::get, () -> { });
                dialogRef.set(dlg);

                // When unlicensed: Enterprise SSO is locked, LLM/Hub SSO controls hidden, BYOA panels hidden, callout shown
                assertFalse(dlg.isSsoEditorUnlockedForTest());
                assertFalse(dlg.isLlmSsoVisibleForTest());
                assertFalse(dlg.isHubSsoVisibleForTest());
                assertFalse(dlg.isEmailByoaVisibleForTest());
                assertTrue(dlg.isEmailByoaCalloutVisibleForTest());
                assertFalse(dlg.isCalendarByoaVisibleForTest());
                assertTrue(dlg.isCalendarByoaCalloutVisibleForTest());

                // When commercial license is activated: all enterprise controls unlock in place
                entitled.set(true);
                dlg.refreshEntitlementUi();
                assertTrue(dlg.isSsoEditorUnlockedForTest());
                assertTrue(dlg.isLlmSsoVisibleForTest());
                assertTrue(dlg.isHubSsoVisibleForTest());
                assertTrue(dlg.isEmailByoaVisibleForTest());
                assertFalse(dlg.isEmailByoaCalloutVisibleForTest());
                assertTrue(dlg.isCalendarByoaVisibleForTest());
                assertFalse(dlg.isCalendarByoaCalloutVisibleForTest());

                // Configure an Enterprise SSO profile (with independent audience & RFC 8707 resource) + Email BYOA override and save
                dlg.configureSsoProfileForTest(
                        "corp-okta",
                        "Corp Okta",
                        "https://acme.okta.com/oauth2/default",
                        "okta-client-1",
                        "api://smile-serve",
                        "https://serve.corp.internal/v1",
                        "super-secret-oidc-client-secret",
                        "/etc/ssl/corp-ca.pem",
                        "super-secret-truststore-pwd"
                );
                dlg.configureEmailByoaForTest(
                        "exec@contoso.example",
                        EmailConfig.Provider.MSGRAPH,
                        "contoso-byoa-client",
                        "contoso.onmicrosoft.com",
                        "super-secret-byoa-ms-secret"
                );
                dlg.saveAllConfigurationsForTest();
            });

            // Then: sso.json and email.json persisted non-secret metadata only; secrets live in SecretStore
            assertTrue(Files.isRegularFile(ssoPath));
            String ssoJson = Files.readString(ssoPath, StandardCharsets.UTF_8);
            assertTrue(ssoJson.contains("corp-okta"));
            assertTrue(ssoJson.contains("https://acme.okta.com/oauth2/default"));
            assertFalse(ssoJson.contains("super-secret-oidc-client-secret"));
            assertFalse(ssoJson.contains("super-secret-truststore-pwd"));
            assertEquals("super-secret-oidc-client-secret",
                    SharedSecrets.resolveSsoClientSecret(secrets, "corp-okta").orElseThrow());
            assertEquals("super-secret-truststore-pwd",
                    SharedSecrets.resolveSsoTruststorePassword(secrets, "corp-okta").orElseThrow());

            SsoConfig savedSso = SsoConfig.load(ssoPath);
            SsoConfig.OidcProfile savedProfile = savedSso.findProfile("corp-okta").orElseThrow();
            assertEquals("api://smile-serve", savedProfile.audience());
            assertEquals("https://serve.corp.internal/v1", savedProfile.resource());

            // Verify reloading in a fresh SettingsDialog preserves audience and resource independently and supports clearing resource
            AtomicReference<SettingsDialog> reloadDialogRef = new AtomicReference<>();
            try {
                SwingUtilities.invokeAndWait(() -> {
                    SettingsDialog dlg2 = new SettingsDialog(null, prefs, secrets, entitled::get, () -> { });
                    reloadDialogRef.set(dlg2);
                    assertEquals("api://smile-serve", dlg2.ssoAudienceTextForTest());
                    assertEquals("https://serve.corp.internal/v1", dlg2.ssoResourceTextForTest());

                    // Clear resource while keeping audience unchanged
                    dlg2.updateSsoAudienceAndResourceForTest("corp-okta", "api://smile-serve", "");
                    dlg2.saveAllConfigurationsForTest();
                });
            } finally {
                SettingsDialog dlg2 = reloadDialogRef.get();
                if (dlg2 != null) {
                    SwingUtilities.invokeAndWait(dlg2::dispose);
                }
            }
            SsoConfig clearedResourceSso = SsoConfig.load(ssoPath);
            SsoConfig.OidcProfile clearedProfile = clearedResourceSso.findProfile("corp-okta").orElseThrow();
            assertEquals("api://smile-serve", clearedProfile.audience());
            assertNull(clearedProfile.resource());

            assertTrue(Files.isRegularFile(emailPath));
            String emailJson = Files.readString(emailPath, StandardCharsets.UTF_8);
            assertTrue(emailJson.contains("contoso-byoa-client"));
            assertTrue(emailJson.contains("contoso.onmicrosoft.com"));
            assertFalse(emailJson.contains("super-secret-byoa-ms-secret"));
            assertEquals("super-secret-byoa-ms-secret",
                    SharedSecrets.resolveEmailClientSecret(secrets, "exec@contoso.example").orElseThrow());
        } finally {
            SettingsDialog dlg = dialogRef.get();
            if (dlg != null) {
                SwingUtilities.invokeAndWait(dlg::dispose);
            }
            prefs.removeNode();
        }
    }
}
