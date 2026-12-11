/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * Smile extension fields for {@code PATCH /conversations/{id}}.
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
@JsonIgnoreProperties(ignoreUnknown = true)
public class PatchConversationRequest {
    /** New title (≤256 chars). */
    public String title;
    /** Pin or unpin in the sidebar. */
    public Boolean pinned;
    /** Optional model id update. */
    public String modelId;
    /** Optional agent mode flag update. */
    public Boolean agentMode;
}
