/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.serve.chat;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class ApiErrorMapperTest {
    @Test
    @SuppressWarnings("unchecked")
    void clientErrorGetsAnOpenAiBody() {
        Response r = new ApiErrorMapper().toResponse(new BadRequestException("prompt too long"));
        assertEquals(400, r.getStatus());
        Map<String, Object> error = (Map<String, Object>) ((Map<String, Object>) r.getEntity()).get("error");
        assertEquals("prompt too long", error.get("message"));
        assertEquals("invalid_request_error", error.get("type"));
        assertEquals(400, error.get("code"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void serverErrorIsTyped() {
        Response r = new ApiErrorMapper().toResponse(new WebApplicationException("does not fit", 503));
        assertEquals(503, r.getStatus());
        assertEquals("server_error", ((Map<String, Object>) ((Map<String, Object>) r.getEntity()).get("error")).get("type"));
    }

    @Test
    void anErrorWithABodyIsLeftAlone() {
        Response own = Response.status(409).entity("mine").build();
        assertSame(own, new ApiErrorMapper().toResponse(new WebApplicationException(own)));
    }
}
