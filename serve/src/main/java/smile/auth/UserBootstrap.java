/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.auth;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.sql.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.panache.common.Page;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import smile.serve.model.ModelCatalog;

/**
 * Bootstraps {@link UserCache} at startup: migrates legacy H2 {@code app_user.auth_provider}
 * {@code ENUM}/check constraints to {@code VARCHAR(16)}, preloads existing OIDC users when
 * OIDC mode is active or local {@code me} is disabled, or creates the local {@code me}
 * account when local-me auto-login is enabled.
 */
@ApplicationScoped
public class UserBootstrap {
    private static final Logger LOG = Logger.getLogger(UserBootstrap.class);
    private static final int OIDC_PRELOAD_LIMIT = 10_000;

    @Inject
    DataSource dataSource;

    @Inject
    UserService userService;

    @Inject
    UserCache userCache;

    @Inject
    ModelCatalog modelCatalog;

    @Inject
    OidcAuthProvider oidcAuthProvider;

    @Inject
    AuthConfig authConfig;

    void onStart(@Observes StartupEvent event) {
        migrateLegacyAuthProviderColumn(dataSource);
        QuarkusTransaction.requiringNew().run(this::bootstrapUsers);
    }

    private void bootstrapUsers() {
        boolean oidcActive = oidcAuthProvider != null && oidcAuthProvider.isActive();
        boolean localMeDisabled = authConfig != null && !authConfig.localMeEnabled();
        if (oidcActive || localMeDisabled) {
            List<User> oidcUsers = User.<User>find("authProvider", AuthProviderKind.OIDC)
                    .page(Page.of(0, OIDC_PRELOAD_LIMIT))
                    .list();
            for (User user : oidcUsers) {
                userCache.register(user);
            }
            return;
        }
        if (modelCatalog.isEmpty()) {
            return;
        }
        userCache.register(userService.findOrCreateMe());
    }

    /**
     * Widens a legacy H2 {@code app_user.auth_provider} column created as an H2
     * {@code ENUM('GOOGLE', 'LOCAL')} (or constrained by a legacy {@code IN (...)}
     * {@code CHECK} constraint) to plain {@code VARCHAR(16) NOT NULL}.
     *
     * <p>Hibernate's {@code schema-management.strategy=update} does not widen
     * existing {@code ENUM} types or {@code CHECK} constraints when new
     * {@link AuthProviderKind} constants are added. No-op on non-H2 databases
     * (e.g. PostgreSQL) and on already-migrated schemas.
     */
    static void migrateLegacyAuthProviderColumn(DataSource dataSource) {
        if (dataSource == null) {
            return;
        }
        try (Connection conn = dataSource.getConnection()) {
            DatabaseMetaData meta = conn.getMetaData();
            if (meta == null || !"H2".equalsIgnoreCase(meta.getDatabaseProductName())) {
                return;
            }
            widenH2AuthProviderColumn(conn);
            dropLegacyH2AuthProviderChecks(conn);
        } catch (SQLException e) {
            LOG.warn("Failed to migrate legacy app_user.auth_provider column", e);
        }
    }

    private static void widenH2AuthProviderColumn(Connection conn) throws SQLException {
        String dataType = null;
        String sql = """
                SELECT DATA_TYPE
                FROM INFORMATION_SCHEMA.COLUMNS
                WHERE TABLE_SCHEMA = SCHEMA()
                  AND UPPER(TABLE_NAME) = 'APP_USER'
                  AND UPPER(COLUMN_NAME) = 'AUTH_PROVIDER'
                """;
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) {
                dataType = rs.getString(1);
            }
        }
        if (dataType != null && !"CHARACTER VARYING".equalsIgnoreCase(dataType)) {
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("ALTER TABLE app_user ALTER COLUMN auth_provider VARCHAR(16) NOT NULL");
            }
            LOG.infof("Migrated legacy app_user.auth_provider column from %s to VARCHAR(16)", dataType);
        }
    }

    private static void dropLegacyH2AuthProviderChecks(Connection conn) throws SQLException {
        List<String> constraintNames = new ArrayList<>();
        String sql = """
                SELECT tc.CONSTRAINT_NAME, cc.CHECK_CLAUSE
                FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS tc
                JOIN INFORMATION_SCHEMA.CHECK_CONSTRAINTS cc
                  ON tc.CONSTRAINT_CATALOG = cc.CONSTRAINT_CATALOG
                 AND tc.CONSTRAINT_SCHEMA = cc.CONSTRAINT_SCHEMA
                 AND tc.CONSTRAINT_NAME = cc.CONSTRAINT_NAME
                WHERE tc.TABLE_SCHEMA = SCHEMA()
                  AND UPPER(tc.TABLE_NAME) = 'APP_USER'
                  AND tc.CONSTRAINT_TYPE = 'CHECK'
                """;
        try (Statement stmt = conn.createStatement(); ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                String name = rs.getString(1);
                String clause = rs.getString(2);
                if (name != null && isLegacyAuthProviderValueCheck(clause)) {
                    constraintNames.add(name);
                }
            }
        }
        for (String name : constraintNames) {
            String quoted = "\"" + name.replace("\"", "\"\"") + "\"";
            try (Statement stmt = conn.createStatement()) {
                stmt.execute("ALTER TABLE app_user DROP CONSTRAINT IF EXISTS " + quoted);
            }
            LOG.infof("Dropped legacy check constraint %s on app_user.auth_provider", name);
        }
    }

    private static boolean isLegacyAuthProviderValueCheck(String clause) {
        if (clause == null) {
            return false;
        }
        String upper = clause.toUpperCase(Locale.ROOT);
        return upper.contains("AUTH_PROVIDER")
                && !upper.contains("IS NOT NULL")
                && (upper.contains(" IN(") || upper.contains(" IN ("));
    }
}
