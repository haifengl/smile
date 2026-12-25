/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm;

import java.util.List;

/**
 * The text of a recording.
 *
 * @param text the whole text.
 * @param language the ISO 639 code of the language, detected or as asked for.
 * @param duration the length of the recording in seconds.
 * @param segments the timed parts of the text, empty unless timestamps were asked for.
 *
 * @author Haifeng Li
 */
public record Transcription(String text, String language, double duration, List<Segment> segments) {
    /**
     * A timed part of the text.
     *
     * @param start the start in seconds from the beginning of the recording.
     * @param end the end in seconds.
     * @param text the text.
     */
    public record Segment(double start, double end, String text) { }
}
