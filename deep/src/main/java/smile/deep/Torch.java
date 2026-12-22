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
package smile.deep;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import smile.torch.smile_torch_h;

/**
 * Process-wide LibTorch information.
 *
 * @author Haifeng Li
 */
public interface Torch {
    /**
     * Returns the version of the LibTorch that the native library was compiled against.
     * @return the version string, e.g. {@code "2.16.0"}.
     */
    static String libtorchVersion() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment buf = arena.allocate(ValueLayout.JAVA_BYTE, 64);
            if (smile_torch_h.smile_torch_version(buf, 64) != 0) {
                throw new IllegalStateException("smile_torch_version failed");
            }
            return buf.getString(0);
        }
    }
}
