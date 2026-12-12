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

import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.prefs.Preferences;
import ioa.agent.email.SharedSecrets;
import ioa.agent.identity.CommercialEntitlementException;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.TlsContext;
import ioa.agent.identity.oidc.EnterpriseOidcFlow;
import ioa.agent.identity.oidc.OidcDiscovery;
import ioa.agent.identity.oidc.OidcSession;
import ioa.agent.identity.oidc.OidcTlsSupport;
import ioa.agent.identity.oidc.OidcTokenManager;
import ioa.agent.identity.oidc.SsoConfig;
import photos.sluice.secrets.SecretStore;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.ParentCommand;
import smile.studio.SmileStudio;
import smile.studio.license.LicenseStore;

/**
 * CLI entry point for Enterprise OIDC SSO session management ({@code smile sso}).
 *
 * <p>Delegates all OIDC discovery, PKCE / Device Code / Client Credentials login flows,
 * and cross-process token caching to {@code ioa.agent.identity.oidc.*}.
 *
 * <pre>
 * smile sso login [profile] [--device] [--timeout 180]
 * smile sso status [profile]
 * smile sso logout [profile]
 * smile sso test [profile]
 * </pre>
 *
 * @author Haifeng Li
 */
@Command(
        name = "smile sso",
        versionProvider = VersionProvider.class,
        description = "Manage Enterprise OIDC SSO sessions.",
        mixinStandardHelpOptions = true,
        subcommands = {
                Sso.Login.class,
                Sso.Status.class,
                Sso.Logout.class,
                Sso.TestCommand.class
        }
)
public class Sso implements Callable<Integer> {

    private final OidcTokenManager tokenManager;
    private final SecretStore secrets;
    private final OidcDiscovery discovery;
    private final Consumer<URI> browserLauncher;
    private final PrintStream out;
    private final PrintStream err;

    /** Default CLI constructor using Studio's shared {@link OidcTokenManager} and {@link SecretStore}. */
    public Sso() {
        this(null, null, new OidcDiscovery(), null, System.out, System.err);
    }

    /** Package-private constructor for deterministic unit testing. */
    Sso(
            OidcTokenManager tokenManager,
            SecretStore secrets,
            OidcDiscovery discovery,
            Consumer<URI> browserLauncher,
            PrintStream out,
            PrintStream err
    ) {
        this.tokenManager = tokenManager;
        this.secrets = secrets;
        this.discovery = discovery != null ? discovery : new OidcDiscovery();
        this.browserLauncher = browserLauncher;
        this.out = out != null ? out : System.out;
        this.err = err != null ? err : System.err;
    }

    @Override
    public Integer call() {
        CommandLine.usage(this, out);
        return 0;
    }

    private void ensureEntitlementHostBridge() {
        EnterpriseEntitlement.registerHostProvider(() -> new LicenseStore(
                Preferences.userNodeForPackage(SmileStudio.class),
                activeSecrets()
        ).load().isCommercialEntitled());
    }

    private OidcTokenManager activeTokenManager() {
        if (tokenManager != null) {
            return tokenManager;
        }
        OidcTokenManager manager = OidcTokenManager.getInstance();
        manager.reload(SsoConfig.load(), activeSecrets());
        return manager;
    }

    private SecretStore activeSecrets() {
        return secrets != null ? secrets : SharedSecrets.store();
    }

    private Optional<SsoConfig.OidcProfile> resolveProfile(OidcTokenManager manager, String profileId) {
        SsoConfig cfg = manager.config();
        return cfg.findProfile(profileId);
    }

    private HttpClient buildHttpClient(SsoConfig.OidcProfile profile) {
        TlsContext tls = null;
        if (profile.truststorePath() != null && !profile.truststorePath().isBlank()) {
            String pwd = SharedSecrets.resolveSsoTruststorePassword(activeSecrets(), profile.id()).orElse(null);
            tls = OidcTlsSupport.buildMergedTls(Path.of(profile.truststorePath()), pwd);
        }
        return OidcTlsSupport.newHttpClientBuilder(tls).build();
    }

    /** Signs into an Enterprise OIDC SSO profile via PKCE, Device Code, or Client Credentials. */
    @Command(name = "login", description = "Authenticate with an Enterprise OIDC SSO profile.",
            mixinStandardHelpOptions = true)
    public static class Login implements Callable<Integer> {
        @ParentCommand
        private Sso parent;

        @Parameters(index = "0", arity = "0..1", paramLabel = "<profile>",
                description = "OIDC profile ID from sso.json (defaults to defaultProfile).")
        private String profileId;

        @Option(names = {"--device"},
                description = "Use RFC 8628 Device Authorization Grant (for headless or SSH sessions).")
        private boolean device;

        @Option(names = {"--timeout"}, paramLabel = "<seconds>", defaultValue = "180",
                description = "Maximum wait time in seconds (default: 180).")
        private int timeoutSeconds = 180;

        @Override
        public Integer call() {
            parent.ensureEntitlementHostBridge();
            try {
                EnterpriseEntitlement.requireCommercial("Enterprise OIDC SSO");
                OidcTokenManager manager = parent.activeTokenManager();
                Optional<SsoConfig.OidcProfile> profileOpt = parent.resolveProfile(manager, profileId);
                if (profileOpt.isEmpty()) {
                    parent.err.println("Error: OIDC SSO profile not found: "
                            + (profileId == null || profileId.isBlank() ? "(default)" : profileId));
                    return 1;
                }
                SsoConfig.OidcProfile profile = profileOpt.get();
                String clientSecret = SharedSecrets.resolveSsoClientSecret(parent.activeSecrets(), profile.id())
                        .orElse(null);
                Duration timeout = Duration.ofSeconds(Math.max(5, timeoutSeconds));

                OidcSession session;
                try (HttpClient http = parent.buildHttpClient(profile)) {
                    if (profile.authMode() == SsoConfig.AuthMode.CLIENT_CREDENTIALS) {
                        session = EnterpriseOidcFlow.acquireClientCredentials(
                                profile, clientSecret, profile.resource(), profile.scopes(), parent.discovery, http);
                    } else if (device || profile.authMode() == SsoConfig.AuthMode.DEVICE_CODE) {
                        session = EnterpriseOidcFlow.loginDeviceCode(
                                profile,
                                clientSecret,
                                parent.discovery,
                                http,
                                prompt -> {
                                    parent.out.println("To sign in, open: " + prompt.verificationUri());
                                    if (prompt.verificationUriComplete() != null && !prompt.verificationUriComplete().isBlank()) {
                                        parent.out.println("Direct URL:      " + prompt.verificationUriComplete());
                                    }
                                    parent.out.println("Enter code:      " + prompt.userCode());
                                },
                                timeout
                        );
                    } else {
                        session = EnterpriseOidcFlow.loginPkce(
                                profile, clientSecret, parent.discovery, http, parent.browserLauncher, timeout);
                    }
                }
                manager.saveSession(session);
                String who = (session.email() != null && !session.email().isBlank())
                        ? session.email() : session.subject();
                parent.out.println("Signed in to profile '" + profile.id() + "' as " + who
                        + " (expires " + Instant.ofEpochSecond(session.expiresAtEpochSec()) + ").");
                return 0;
            } catch (CommercialEntitlementException ex) {
                parent.err.println("Error: " + ex.getMessage());
                return 1;
            } catch (Exception ex) {
                parent.err.println("Error: SSO login failed: " + ex.getMessage());
                return 1;
            }
        }
    }

    /** Displays session status for one or all configured Enterprise OIDC SSO profiles. */
    @Command(name = "status", description = "Show current Enterprise OIDC SSO session status.",
            mixinStandardHelpOptions = true)
    public static class Status implements Callable<Integer> {
        @ParentCommand
        private Sso parent;

        @Parameters(index = "0", arity = "0..1", paramLabel = "<profile>",
                description = "Optional OIDC profile ID (omit to list all configured profiles).")
        private String profileId;

        @Override
        public Integer call() {
            OidcTokenManager manager = parent.activeTokenManager();
            SsoConfig cfg = manager.config();
            if (cfg.profiles().isEmpty()) {
                parent.out.println("No Enterprise OIDC SSO profiles configured.");
                return 0;
            }
            List<SsoConfig.OidcProfile> targets;
            if (profileId != null && !profileId.isBlank()) {
                Optional<SsoConfig.OidcProfile> found = cfg.findProfile(profileId);
                if (found.isEmpty()) {
                    parent.err.println("Error: OIDC SSO profile not found: " + profileId);
                    return 1;
                }
                targets = List.of(found.get());
            } else {
                targets = cfg.profiles();
            }
            for (SsoConfig.OidcProfile p : targets) {
                Optional<OidcSession> sessionOpt = manager.sessionStatus(p.id());
                boolean isDefault = p.id().equalsIgnoreCase(cfg.defaultProfile());
                String marker = isDefault ? " (default)" : "";
                if (sessionOpt.isPresent()) {
                    OidcSession s = sessionOpt.get();
                    String who = (s.email() != null && !s.email().isBlank()) ? s.email() : s.subject();
                    Instant exp = Instant.ofEpochSecond(s.expiresAtEpochSec());
                    String state = exp.isAfter(Instant.now()) ? "ACTIVE" : "EXPIRED";
                    parent.out.println(p.id() + marker + ": " + state + " — " + who + " (expires " + exp + ")");
                } else {
                    parent.out.println(p.id() + marker + ": NOT SIGNED IN");
                }
            }
            return 0;
        }
    }

    /** Signs out of an Enterprise OIDC SSO profile and clears persisted tokens. */
    @Command(name = "logout", description = "Sign out and clear cached tokens for an OIDC profile.",
            mixinStandardHelpOptions = true)
    public static class Logout implements Callable<Integer> {
        @ParentCommand
        private Sso parent;

        @Parameters(index = "0", arity = "0..1", paramLabel = "<profile>",
                description = "OIDC profile ID from sso.json (defaults to defaultProfile).")
        private String profileId;

        @Override
        public Integer call() {
            OidcTokenManager manager = parent.activeTokenManager();
            Optional<SsoConfig.OidcProfile> profileOpt = parent.resolveProfile(manager, profileId);
            String targetId = profileOpt.map(SsoConfig.OidcProfile::id)
                    .orElse(profileId != null ? profileId.trim() : "");
            if (targetId.isEmpty()) {
                parent.err.println("Error: No OIDC SSO profile specified or configured.");
                return 1;
            }
            manager.signOut(targetId);
            parent.out.println("Signed out of SSO profile '" + targetId + "'.");
            return 0;
        }
    }

    /** Tests OIDC discovery and verifies cached/refreshable session availability for a profile. */
    @Command(name = "test", description = "Test OIDC discovery and token availability for a profile.",
            mixinStandardHelpOptions = true)
    public static class TestCommand implements Callable<Integer> {
        @ParentCommand
        private Sso parent;

        @Parameters(index = "0", arity = "0..1", paramLabel = "<profile>",
                description = "OIDC profile ID from sso.json (defaults to defaultProfile).")
        private String profileId;

        @Override
        public Integer call() {
            parent.ensureEntitlementHostBridge();
            try {
                EnterpriseEntitlement.requireCommercial("Enterprise OIDC SSO");
                OidcTokenManager manager = parent.activeTokenManager();
                Optional<SsoConfig.OidcProfile> profileOpt = parent.resolveProfile(manager, profileId);
                if (profileOpt.isEmpty()) {
                    parent.err.println("Error: OIDC SSO profile not found: "
                            + (profileId == null || profileId.isBlank() ? "(default)" : profileId));
                    return 1;
                }
                SsoConfig.OidcProfile profile = profileOpt.get();
                try (HttpClient http = parent.buildHttpClient(profile)) {
                    OidcDiscovery.Metadata meta = parent.discovery.resolve(profile, http);
                    parent.out.println("Discovery OK: issuer=" + meta.issuer()
                            + ", token_endpoint=" + meta.tokenEndpoint());
                }
                Optional<OidcSession> session = manager.sessionStatus(profile.id());
                if (session.isPresent() || profile.authMode() == SsoConfig.AuthMode.CLIENT_CREDENTIALS) {
                    String token = manager.getAccessToken(profile.id(), profile.resource(), profile.scopes());
                    parent.out.println("Token OK: acquired fresh Bearer token (length=" + token.length() + ").");
                } else {
                    parent.out.println("Session status: NOT SIGNED IN (run 'smile sso login " + profile.id() + "').");
                }
                return 0;
            } catch (CommercialEntitlementException ex) {
                parent.err.println("Error: " + ex.getMessage());
                return 1;
            } catch (Exception ex) {
                parent.err.println("Error: SSO test failed: " + ex.getMessage());
                return 1;
            }
        }
    }
}
