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

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.IntStream;

/**
 * A model that turns speech into text. It takes audio samples and knows nothing
 * of audio file formats or of the protocol of a server.
 *
 * @author Haifeng Li
 */
public interface SpeechToTextModel extends AutoCloseable {
    /**
     * Transcribes a recording.
     *
     * @param pcm 16 kHz mono samples in [-1, 1].
     * @param options the options.
     * @return the transcription.
     * @throws IllegalArgumentException if there are no samples, a sample is not finite
     *                                  or the model does not support an option.
     */
    default Transcription transcribe(float[] pcm, TranscriptionOptions options) {
        return transcribe(pcm, options, null);
    }

    /**
     * Transcribes a recording and reports the text as it is produced.
     *
     * @param pcm 16 kHz mono samples in [-1, 1].
     * @param options the options.
     * @param listener receives the pieces of the text in order; together they are the
     *                 text of the result. Null for no reports.
     * @return the transcription.
     * @throws IllegalArgumentException if there are no samples, a sample is not finite
     *                                  or the model does not support an option.
     */
    Transcription transcribe(float[] pcm, TranscriptionOptions options, Consumer<String> listener);

    /**
     * Transcribes several recordings. A model may process them together, which
     * takes less time than one after the other.
     *
     * @param recordings 16 kHz mono samples of each recording.
     * @param options the options of each recording.
     * @return the transcriptions, in the order of the recordings.
     * @throws IllegalArgumentException as for one recording.
     */
    default List<Transcription> transcribe(List<float[]> recordings, List<TranscriptionOptions> options) {
        if (recordings.size() != options.size()) {
            throw new IllegalArgumentException("Every recording needs its options");
        }
        return IntStream.range(0, recordings.size())
                .mapToObj(i -> transcribe(recordings.get(i), options.get(i)))
                .toList();
    }

    /**
     * Returns the languages that the model knows.
     *
     * @return their ISO 639 codes, lower case.
     */
    Set<String> languages();

    @Override
    void close();
}
