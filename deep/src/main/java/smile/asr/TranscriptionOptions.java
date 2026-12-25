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
package smile.asr;

/**
 * The options of a transcription.
 *
 * @param language the ISO 639 code of the spoken language, null to detect it.
 * @param prompt text that came before the recording, or words to expect; null for none.
 * @param timestamps whether to time the segments of the text.
 *
 * @author Haifeng Li
 */
public record TranscriptionOptions(String language, String prompt, boolean timestamps) {
    /**
     * Returns the options that detect the language, with no prompt and no timestamps.
     *
     * @return the default options.
     */
    public static TranscriptionOptions defaults() {
        return new TranscriptionOptions(null, null, false);
    }
}
