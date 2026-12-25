/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * SMILE Serve is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public
 * License along with SMILE Serve. If not, see
 * <https://www.gnu.org/licenses/>.
 */
package smile.serve.asr;

import java.util.List;
import java.util.Locale;
import smile.asr.Transcription;

/**
 * Writes a transcription in the response formats of the OpenAI API.
 *
 * @author Haifeng Li
 */
final class TranscriptionFormats {
    private TranscriptionFormats() { }

    /** How much audio a request used. */
    record Usage(String type, long seconds) {
        static Usage of(Transcription transcription) {
            return new Usage("duration", (long) Math.ceil(transcription.duration()));
        }
    }

    record Json(String text, Usage usage) { }

    record Segment(int id, double start, double end, String text) { }

    record Verbose(String task, String language, double duration, String text, List<Segment> segments, Usage usage) {
        static Verbose of(Transcription t) {
            var segments = t.segments();
            return new Verbose("transcribe", t.language(), t.duration(), t.text(),
                    java.util.stream.IntStream.range(0, segments.size())
                            .mapToObj(i -> new Segment(i, segments.get(i).start(), segments.get(i).end(),
                                    segments.get(i).text()))
                            .toList(),
                    Usage.of(t));
        }
    }

    /** An event of a stream: a piece of the text, the whole text at the end, or an error. */
    record Delta(String type, String delta) { }

    record Done(String type, String text, Usage usage) { }

    record Error(String type, String code, String message) { }

    /** SubRip subtitles. */
    static String srt(List<Transcription.Segment> segments) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            var s = segments.get(i);
            out.append(i + 1).append('\n')
                    .append(time(s.start(), ',')).append(" --> ").append(time(s.end(), ',')).append('\n')
                    .append(s.text()).append("\n\n");
        }
        return out.toString();
    }

    /** WebVTT subtitles. */
    static String vtt(List<Transcription.Segment> segments) {
        StringBuilder out = new StringBuilder("WEBVTT\n\n");
        for (var s : segments) {
            out.append(time(s.start(), '.')).append(" --> ").append(time(s.end(), '.')).append('\n')
                    // A cue's text must not look like markup or another cue's timing.
                    .append(s.text().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
                    .append("\n\n");
        }
        return out.toString();
    }

    private static String time(double seconds, char separator) {
        long millis = Math.round(seconds * 1000);
        return String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d",
                millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60, separator, millis % 1000);
    }
}
