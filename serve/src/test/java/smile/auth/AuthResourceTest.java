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
import java.sql.ResultSet;
import java.sql.Statement;
import javax.sql.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Auth API tests (local {@code me} auto-login via {@code Host: localhost}).
 */
@QuarkusTest
public class AuthResourceTest {

    @Inject
    UserService userService;

    @Inject
    DataSource dataSource;

    @Test
    public void testGivenLocalHostWhenMeThenLoggedInAsMe() {
        given()
            .header("Host", "localhost:8081")
            .when().get("/api/v1/auth/me")
            .then()
                .statusCode(200)
                .body("logged_in", equalTo(true))
                .body("agent_mode", equalTo(false))
                .body("user.external_id", equalTo("me"))
                .body("user.display_name", equalTo("Me"));
    }

    @Test
    public void testGivenRemoteHostWhenMeThenGuestAndBuiltInOAuthDisabled() {
        given()
            .header("Host", "example.com")
            .when().get("/api/v1/auth/me")
            .then()
                .statusCode(200)
                .body("logged_in", equalTo(false))
                .body("agent_mode", equalTo(false))
                .body("google_enabled", equalTo(false))
                .body("microsoft_enabled", equalTo(false));
    }

    @Test
    public void testGivenReverseProxiedHttpsHostWithoutWebClientWhenLoginThenServiceUnavailable() {
        given()
            .header("Host", "example.com")
            .header("X-Forwarded-Proto", "https")
            .redirects().follow(false)
            .when().get("/api/v1/auth/login/google")
            .then()
                .statusCode(503);

        given()
            .header("Host", "example.com")
            .header("X-Forwarded-Proto", "https")
            .redirects().follow(false)
            .when().get("/api/v1/auth/login/microsoft")
            .then()
                .statusCode(503);
    }

    @Test
    public void testGivenGoogleCallbackWithoutStateCookieWhenCallbackThenBadRequest() {
        given()
            .header("Host", "example.com")
            .queryParam("code", "unused")
            .queryParam("state", "unused")
            .when().get("/api/v1/auth/callback/google")
            .then()
                .statusCode(anyOf(is(400), is(503)));
    }

    @Test
    public void testGivenMicrosoftCallbackWithoutStateCookieWhenCallbackThenBadRequest() {
        given()
            .header("Host", "example.com")
            .queryParam("code", "unused")
            .queryParam("state", "unused")
            .when().get("/api/v1/auth/callback/microsoft")
            .then()
                .statusCode(anyOf(is(400), is(503)));
    }

    @Test
    public void testGivenMicrosoftAndOidcUsersWhenUpsertedThenPersistedInVarcharColumn() throws Exception {
        // Given / When
        User ms = userService.upsertMicrosoftUser("ms:test-sub-1", "bob@outlook.com", "Bob", null);
        User oidc = userService.upsertOidcUser("oidc:issuer:carol", "carol@corp.example", "Carol", null);

        // Then — persisted cleanly with expected provider enum values
        assertNotNull(ms.id);
        assertEquals(AuthProviderKind.MICROSOFT, userService.findById(ms.id).authProvider);
        assertNotNull(oidc.id);
        assertEquals(AuthProviderKind.OIDC, userService.findById(oidc.id).authProvider);

        // And — Hibernate schema uses plain VARCHAR (not H2 ENUM) so future providers never fail upgrades
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("""
                     SELECT DATA_TYPE
                     FROM INFORMATION_SCHEMA.COLUMNS
                     WHERE TABLE_SCHEMA = SCHEMA()
                       AND UPPER(TABLE_NAME) = 'APP_USER'
                       AND UPPER(COLUMN_NAME) = 'AUTH_PROVIDER'
                     """)) {
            assertTrue(rs.next());
            assertEquals("CHARACTER VARYING", rs.getString(1));
        }
    }
}
