/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.auth;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * Response for {@code GET /api/v1/auth/me}.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuthMeResponse(
        boolean loggedIn,
        UserProfile user,
        Boolean agentMode,
        Boolean googleEnabled,
        Boolean microsoftEnabled,
        Boolean oidcEnabled,
        Boolean ssoRequired,
        String oidcLabel,
        List<String> roles,
        Boolean admin,
        String logoutUrl
) {
    public AuthMeResponse(boolean loggedIn, UserProfile user) {
        this(loggedIn, user, null, null, null, false, false, null, null, null, null);
    }

    public AuthMeResponse(
            boolean loggedIn,
            UserProfile user,
            Boolean agentMode,
            Boolean googleEnabled,
            Boolean microsoftEnabled
    ) {
        this(loggedIn, user, agentMode, googleEnabled, microsoftEnabled, false, false, null, null, null, null);
    }

    public AuthMeResponse(
            boolean loggedIn,
            UserProfile user,
            Boolean agentMode,
            Boolean googleEnabled,
            Boolean microsoftEnabled,
            Boolean oidcEnabled,
            Boolean ssoRequired,
            String oidcLabel
    ) {
        this(loggedIn, user, agentMode, googleEnabled, microsoftEnabled,
                oidcEnabled, ssoRequired, oidcLabel, null, null, null);
    }

    public static AuthMeResponse guest() {
        return new AuthMeResponse(false, null, false, null, null, false, false, null, null, null, null);
    }

    public static AuthMeResponse guest(boolean googleEnabled, boolean microsoftEnabled) {
        return new AuthMeResponse(false, null, false, googleEnabled, microsoftEnabled, false, false, null, null, null, null);
    }

    public static AuthMeResponse guest(
            boolean googleEnabled,
            boolean microsoftEnabled,
            boolean oidcEnabled,
            boolean ssoRequired,
            String oidcLabel
    ) {
        return new AuthMeResponse(
                false, null, false, googleEnabled, microsoftEnabled,
                oidcEnabled, ssoRequired, oidcLabel, null, null, null);
    }

    public static AuthMeResponse of(User user) {
        return new AuthMeResponse(true, UserProfile.from(user), null, null, null, false, false, null, null, null, null);
    }

    public static AuthMeResponse of(
            User user,
            boolean agentMode,
            boolean googleEnabled,
            boolean microsoftEnabled
    ) {
        return new AuthMeResponse(
                true, UserProfile.from(user), agentMode, googleEnabled, microsoftEnabled,
                false, false, null, null, null, null);
    }

    public static AuthMeResponse of(
            User user,
            boolean agentMode,
            boolean googleEnabled,
            boolean microsoftEnabled,
            boolean oidcEnabled,
            boolean ssoRequired,
            String oidcLabel
    ) {
        return new AuthMeResponse(
                true,
                UserProfile.from(user),
                agentMode,
                googleEnabled,
                microsoftEnabled,
                oidcEnabled,
                ssoRequired,
                oidcLabel,
                null,
                null,
                null);
    }

    public static AuthMeResponse of(
            User user,
            boolean agentMode,
            boolean googleEnabled,
            boolean microsoftEnabled,
            boolean oidcEnabled,
            boolean ssoRequired,
            String oidcLabel,
            List<String> roles,
            boolean admin,
            String logoutUrl
    ) {
        return new AuthMeResponse(
                true,
                UserProfile.from(user),
                agentMode,
                googleEnabled,
                microsoftEnabled,
                oidcEnabled,
                ssoRequired,
                oidcLabel,
                roles == null ? List.of() : List.copyOf(roles),
                admin,
                logoutUrl);
    }
}
