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
package smile.vision.yolo.postprocess;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiPredicate;

/** Greedy non-maximum suppression within each class. */
public final class Nms {
    private Nms() {
    }

    /**
     * Keeps the best boxes. A candidate is {@code {x1, y1, x2, y2, score, class, ...}}
     * or, for rotated boxes, {@code {cx, cy, w, h, score, class, angle}}.
     *
     * @param candidates the boxes.
     * @param overlaps whether two boxes overlap too much.
     * @param max the most boxes to keep.
     * @return the kept boxes by descending score.
     */
    public static List<float[]> suppress(List<float[]> candidates, BiPredicate<float[], float[]> overlaps, int max) {
        var sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingDouble(c -> -c[4]));
        var kept = new ArrayList<float[]>();
        for (float[] c : sorted) {
            if (kept.size() >= max) break;
            if (kept.stream().noneMatch(k -> k[5] == c[5] && overlaps.test(k, c))) kept.add(c);
        }
        return kept;
    }
}
