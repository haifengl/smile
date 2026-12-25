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

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.asr.Transcription;
import smile.asr.TranscriptionOptions;
import smile.asr.audio.LogMelSpectrogram;
import smile.asr.audio.WavAudio;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Transcribes the evaluation set of {@code deep/tools/whisper_eval.py}, which
 * then scores the output. Runs only if {@code SMILE_WHISPER_EVAL} is
 * {@code float} or {@code half}; {@code SMILE_WHISPER_SEARCH} sets how many
 * seconds before 30 a long recording may be cut.
 */
@Tag("integration")
public class WhisperEvaluationTest {
    private static final Path ROOT = Path.of("model/whisper");
    private static final int BATCH = 16;

    private record Clip(String id, String language, Path path) { }

    @Test
    public void testTranscribeTheEvaluationSet() throws IOException {
        String mode = System.getenv("SMILE_WHISPER_EVAL");
        Assumptions.assumeTrue(mode != null, "SMILE_WHISPER_EVAL is not set");
        ScalarType dtype = mode.equals("float") ? ScalarType.Float : ScalarType.Half;
        String search = System.getenv("SMILE_WHISPER_SEARCH");
        String name = mode + (search == null ? "" : "_search" + search);

        ObjectMapper mapper = new ObjectMapper();
        List<Clip> shorts = new ArrayList<>();
        List<Clip> longs = new ArrayList<>();
        for (String line : Files.readAllLines(ROOT.resolve("eval/clips.jsonl"))) {
            JsonNode clip = mapper.readTree(line);
            (clip.path("kind").asString().equals("short") ? shorts : longs).add(new Clip(
                    clip.path("id").asString(), clip.path("language").asString(),
                    ROOT.resolve(clip.path("path").asString())));
        }

        try (var model = WhisperModel.load(ROOT.resolve("large-v3"), Device.preferredDevice(), dtype);
             var out = new PrintWriter(ROOT.resolve("eval/hyp_" + name + ".jsonl").toFile(), StandardCharsets.UTF_8)) {
            if (search != null) {
                model.chunkSearch = Integer.parseInt(search) * LogMelSpectrogram.SAMPLE_RATE;
            } else {
                shortClips(model, shorts, out, mapper);
            }
            longRecordings(model, longs, out, mapper);
        }
    }

    private static float[] read(Clip clip) throws IOException {
        return WavAudio.read(clip.path(), LogMelSpectrogram.SAMPLE_RATE);
    }

    private static void write(PrintWriter out, ObjectMapper mapper, String id, String text, String language) {
        out.println(mapper.createObjectNode().put("id", id).put("text", text).put("language", language));
    }

    /** Short clips in batches, with their language given and also detected. */
    private static void shortClips(WhisperModel model, List<Clip> clips, PrintWriter out, ObjectMapper mapper)
            throws IOException {
        long begin = System.nanoTime();
        int alone = 0, same = 0;
        for (int from = 0; from < clips.size(); from += BATCH) {
            var batch = clips.subList(from, Math.min(from + BATCH, clips.size()));
            List<float[]> audio = new ArrayList<>();
            for (Clip clip : batch) {
                audio.add(read(clip));
            }
            int[][] start = batch.stream()
                    .map(c -> model.config().startTokens(c.language(), WhisperGenerationConfig.Task.TRANSCRIBE,
                            false, new int[0]))
                    .toArray(int[][]::new);
            try (Tensor encoded = model.encode(audio)) {
                var detected = model.detectLanguages(encoded);
                int[][] tokens = model.decode(encoded, start, null);
                for (int i = 0; i < tokens.length; i++) {
                    write(out, mapper, batch.get(i).id(), model.tokenizer().decode(tokens[i]), detected[i].code());
                }
                // One clip of every fourth batch again on its own.
                if (from % (4 * BATCH) == 0) {
                    try (Tensor single = model.encode(audio.get(0), 0)) {
                        alone++;
                        if (Arrays.equals(tokens[0], model.decode(single, start[0]))) same++;
                    }
                }
            }
        }
        System.out.printf("%d short clips in %.0f s; %d of %d decoded alone as in a batch%n",
                clips.size(), (System.nanoTime() - begin) / 1e9, same, alone);
    }

    /** Long recordings through the public method, without and with timestamps. */
    private static void longRecordings(WhisperModel model, List<Clip> clips, PrintWriter out, ObjectMapper mapper)
            throws IOException {
        double audioSeconds = 0, seconds = 0;
        int streamed = 0, streamedSame = 0;
        for (int i = 0; i < clips.size(); i++) {
            Clip clip = clips.get(i);
            float[] pcm = read(clip);
            long begin = System.nanoTime();
            var plain = model.transcribe(pcm, new TranscriptionOptions(clip.language(), null, false));
            seconds += (System.nanoTime() - begin) / 1e9;
            audioSeconds += plain.duration();
            write(out, mapper, clip.id(), plain.text(), plain.language());

            var timed = model.transcribe(pcm, new TranscriptionOptions(clip.language(), null, true));
            write(out, mapper, clip.id() + "#timestamps", timed.text(), timed.language());
            assertFalse(timed.segments().isEmpty(), clip.id());
            double last = 0;
            for (Transcription.Segment segment : timed.segments()) {
                // Segments of a chunk do not go back in time, and nothing is outside the recording.
                assertTrue(segment.start() >= last - 1e-9 && segment.end() >= segment.start()
                        && segment.end() <= timed.duration() + 1e-9, clip.id() + " " + segment);
                last = segment.start();
            }

            if (i % 10 == 0) {
                StringBuilder pieces = new StringBuilder();
                var detected = model.transcribe(pcm, new TranscriptionOptions(null, null, false), pieces::append);
                assertEquals(clip.language(), detected.language(), clip.id());
                assertEquals(detected.text(), pieces.toString().strip(), clip.id());
                streamed++;
                if (detected.text().equals(plain.text())) streamedSame++;
            }
        }
        System.out.printf("%d long recordings, %.0f s of audio in %.0f s; %d of %d streamed as in batches%n",
                clips.size(), audioSeconds, seconds, streamedSame, streamed);
    }
}
