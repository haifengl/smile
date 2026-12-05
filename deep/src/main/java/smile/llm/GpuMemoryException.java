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
package smile.llm;

/**
 * A forward pass did not fit in the GPU memory left after the model and its caches were loaded. It fails only the request that
 * ran it (the GPU caches are released first); a server maps it to HTTP 503.
 *
 * @author Haifeng Li
 */
public class GpuMemoryException extends IllegalStateException {
    /**
     * Constructor.
     *
     * @param message what did not fit and what to change.
     * @param cause   the underlying CUDA out-of-memory failure.
     */
    public GpuMemoryException(String message, Throwable cause) {
        super(message, cause);
    }
}
