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

import io.quarkus.arc.profile.UnlessBuildProfile;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Gives an HTTP error that has no body the OpenAI error shape, {@code {"error": {"message", "type", "code"}}}, so a client sees why a
 * request was refused (a prompt longer than the context window, an unreadable image, a request that did not fit in GPU memory).
 * An error that already carries an entity is passed through unchanged.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Provider
public class ApiErrorMapper implements ExceptionMapper<WebApplicationException> {
    /** Constructor. */
    public ApiErrorMapper() {
    }

    @Override
    public Response toResponse(WebApplicationException e) {
        Response r = e.getResponse();
        if (r == null || r.hasEntity() || r.getStatus() < 400) {
            return r;
        }
        int status = r.getStatus();
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = Response.Status.fromStatusCode(status) != null
                    ? Response.Status.fromStatusCode(status).getReasonPhrase() : "error";
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", status >= 500 ? "server_error" : "invalid_request_error");
        error.put("code", status);
        return Response.fromResponse(r).type(MediaType.APPLICATION_JSON).entity(Map.of("error", error)).build();
    }
}
