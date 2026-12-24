/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE YOLO is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE YOLO is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE YOLO. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.vision.yolo;

/** The compound scale of a YOLO26 model. */
public enum YoloVariant {
    /** Nano. */
    N(0.50, 0.25, 1024),
    /** Small. */
    S(0.50, 0.50, 1024),
    /** Medium. */
    M(0.50, 1.00, 512),
    /** Large. */
    L(1.00, 1.00, 512),
    /** Extra large. */
    X(1.00, 1.50, 512);

    /** The depth multiplier of repeated blocks. */
    public final double depth;
    /** The width multiplier of channels. */
    public final double width;
    /** The largest number of channels before the width multiplier. */
    public final int maxChannels;

    YoloVariant(double depth, double width, int maxChannels) {
        this.depth = depth;
        this.width = width;
        this.maxChannels = maxChannels;
    }
}
