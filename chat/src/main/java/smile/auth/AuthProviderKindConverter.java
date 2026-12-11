/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.auth;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

/**
 * Maps {@link AuthProviderKind} to a plain {@code VARCHAR} column instead of a
 * dialect-specific {@code ENUM} type or {@code CHECK} constraint so adding new
 * authentication providers never breaks existing databases on upgrade.
 */
@Converter
public class AuthProviderKindConverter implements AttributeConverter<AuthProviderKind, String> {

    @Override
    public String convertToDatabaseColumn(AuthProviderKind attribute) {
        return attribute == null ? null : attribute.name();
    }

    @Override
    public AuthProviderKind convertToEntityAttribute(String dbData) {
        return dbData == null ? null : AuthProviderKind.valueOf(dbData);
    }
}
