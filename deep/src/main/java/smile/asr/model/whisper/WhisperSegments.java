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
package smile.asr.model.whisper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import smile.asr.Transcription;

/**
 * Reads the timed segments out of the tokens of a window, which are of the form
 * {@code <start> text <end> <start> text <end> ...}. The last end may be missing.
 *
 * @author Haifeng Li
 */
final class WhisperSegments {
    private WhisperSegments() { }

    /**
     * Reads the segments.
     *
     * @param tokens the generated tokens of a window, with timestamps.
     * @param tokenizer the tokenizer.
     * @param offset the start of the window in the recording, in seconds.
     * @param duration the length of the audio in the window, which no time exceeds.
     * @return the segments that have text.
     */
    static List<Transcription.Segment> parse(int[] tokens, WhisperTokenizer tokenizer,
                                             double offset, double duration) {
        List<Transcription.Segment> segments = new ArrayList<>();
        double start = 0;
        int from = 0; // the first text token of the open segment
        for (int i = 0; i <= tokens.length; i++) {
            boolean end = i == tokens.length;
            if (!end && !tokenizer.isTimestamp(tokens[i])) continue;

            double time = end ? duration : Math.min(tokenizer.seconds(tokens[i]), duration);
            if (i > from) {
                String text = tokenizer.decode(Arrays.copyOfRange(tokens, from, i)).strip();
                if (!text.isEmpty()) {
                    segments.add(new Transcription.Segment(offset + start, offset + Math.max(start, time), text));
                }
            }
            start = time;
            from = i + 1;
        }
        return segments;
    }
}
