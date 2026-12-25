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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import smile.asr.SpeechToTextModel;
import smile.asr.Transcription;
import smile.asr.TranscriptionOptions;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.*;

/** The HTTP side of transcription, with a model that answers without audio processing. */
@QuarkusTest
public class TranscriptionResourceTest {
    private static final String URL = "/v1/audio/transcriptions";

    @Inject
    AsrService service;

    private final List<TranscriptionOptions> seen = new CopyOnWriteArrayList<>();
    /** The sizes of the batches given to the model. */
    private final List<Integer> batches = new CopyOnWriteArrayList<>();
    /** Each batch takes a permit, which holds the model busy until there is one. */
    private volatile Semaphore gate;

    private class FakeModel implements SpeechToTextModel {
        @Override
        public Transcription transcribe(float[] pcm, TranscriptionOptions options, Consumer<String> listener) {
            seen.add(options);
            if (listener != null) {
                listener.accept("Hello ");
                listener.accept("<world>");
            }
            var segments = options.timestamps()
                    ? List.of(new Transcription.Segment(0, 1.5, "Hello"), new Transcription.Segment(3661.25, 3662, "<world>"))
                    : List.<Transcription.Segment>of();
            return new Transcription("Hello <world>", "en", pcm.length / 16000.0, segments);
        }

        @Override
        public List<Transcription> transcribe(List<float[]> recordings, List<TranscriptionOptions> options) {
            batches.add(recordings.size());
            Semaphore permits = gate;
            if (permits != null) {
                try {
                    assertTrue(permits.tryAcquire(30, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            if (options.stream().anyMatch(o -> "boom".equals(o.prompt()))) {
                throw new IllegalStateException("boom");
            }
            return SpeechToTextModel.super.transcribe(recordings, options);
        }

        @Override
        public Set<String> languages() {
            return Set.of("en", "fr");
        }

        @Override
        public void close() { }
    }

    @BeforeEach
    void setUp() {
        service.use(new FakeModel(), "whisper");
    }

    @AfterEach
    void tearDown() {
        service.use(null, "unknown"); // other tests list the loaded models
    }

    /** Silence as 16-bit mono PCM. */
    private static byte[] wav(int rate, int samples) {
        ByteBuffer b = ByteBuffer.allocate(44 + 2 * samples).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + 2 * samples);
        b.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        b.putShort((short) 1).putShort((short) 1).putInt(rate);
        b.putInt(2 * rate).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(2 * samples);
        return b.array();
    }

    private static RequestSpecification upload(byte[] file) {
        return given().multiPart("model", "whisper").multiPart("file", "a.wav", file, "audio/wav");
    }

    private static RequestSpecification speech() {
        return upload(wav(16000, 24000));
    }

    @Test
    public void testJsonIsTheDefault() {
        speech().post(URL).then().statusCode(200)
                .body("text", equalTo("Hello <world>"))
                .body("usage.type", equalTo("duration"))
                .body("usage.seconds", equalTo(2));
        assertEquals(new TranscriptionOptions(null, null, false), seen.getLast());
    }

    @Test
    public void testTextAndSubtitles() {
        speech().multiPart("response_format", "text").post(URL).then().statusCode(200)
                .contentType(containsString("text/plain")).body(equalTo("Hello <world>\n"));
        speech().multiPart("response_format", "srt").post(URL).then().statusCode(200)
                .body(equalTo("1\n00:00:00,000 --> 00:00:01,500\nHello\n\n"
                        + "2\n01:01:01,250 --> 01:01:02,000\n<world>\n\n"));
        speech().multiPart("response_format", "vtt").post(URL).then().statusCode(200)
                .body(equalTo("WEBVTT\n\n00:00:00.000 --> 00:00:01.500\nHello\n\n"
                        + "01:01:01.250 --> 01:01:02.000\n&lt;world&gt;\n\n"));
        assertTrue(seen.getLast().timestamps());
    }

    @Test
    public void testVerboseJson() {
        speech().multiPart("response_format", "verbose_json")
                .multiPart("timestamp_granularities[]", "segment")
                .multiPart("language", "FR").multiPart("prompt", "x".repeat(3000)).multiPart("temperature", "0.0")
                .post(URL).then().statusCode(200)
                .body("task", equalTo("transcribe"))
                .body("duration", equalTo(1.5f))
                .body("segments", hasSize(2))
                .body("segments.id", hasItem(1));
        assertEquals("fr", seen.getLast().language());
        assertEquals(3000, seen.getLast().prompt().length());
    }

    @Test
    public void testStream() {
        String events = speech().multiPart("stream", "true").post(URL).then().statusCode(200)
                .contentType(containsString("text/event-stream")).extract().asString();
        assertEquals("""
                data: {"type":"transcript.text.delta","delta":"Hello "}

                data: {"type":"transcript.text.delta","delta":"<world>"}

                data: {"type":"transcript.text.done","text":"Hello <world>","usage":{"type":"duration","seconds":2}}

                """, events);
    }

    private static void rejects(RequestSpecification request, int status, String message) {
        request.post(URL).then().statusCode(status)
                .body("error.message", containsString(message))
                .body("error.code", equalTo(status));
    }

    @Test
    public void testBadRequests() {
        rejects(given().multiPart("file", "a.wav", wav(16000, 10), "audio/wav"), 400, "model is required");
        rejects(given().multiPart("model", "whisper"), 400, "file is required");
        rejects(given().multiPart("model", "other").multiPart("file", "a.wav", wav(16000, 10), "audio/wav"),
                404, "does not exist");
        rejects(speech().multiPart("response_format", "xml"), 400, "response_format");
        rejects(speech().multiPart("temperature", "0.7"), 400, "temperature");
        rejects(speech().multiPart("temperature", "warm"), 400, "temperature");
        rejects(speech().multiPart("language", "xx"), 400, "Unsupported language");
        rejects(speech().multiPart("include[]", "logprobs"), 400, "include");
        rejects(speech().multiPart("stream", "yes"), 400, "stream");
        rejects(speech().multiPart("stream", "true").multiPart("response_format", "srt"), 400, "stream");
        rejects(speech().multiPart("timestamp_granularities[]", "segment"), 400, "verbose_json");
        rejects(speech().multiPart("response_format", "verbose_json")
                .multiPart("timestamp_granularities[]", "word"), 400, "segment");
        rejects(upload("ID3 not a wav".getBytes(StandardCharsets.US_ASCII)), 400, "WAV");
        rejects(upload(wav(16000, 0)), 400, "empty");
        rejects(upload(wav(4000, 1801 * 4000)), 400, "longer than");
        rejects(upload(wav(16000, 13_200_000)), 413, "larger than");
        assertTrue(seen.isEmpty());
    }

    @Test
    public void testWaitingRequestsAreTranscribedTogether() throws Exception {
        gate = new Semaphore(0);
        try (var threads = Executors.newFixedThreadPool(12)) {
            var first = threads.submit(() -> run("a", 1));
            await(() -> batches.size() == 1);
            // These arrive while the model is busy, each with a recording of its own length.
            var others = IntStream.rangeClosed(2, 11).mapToObj(i -> threads.submit(() -> run("b", i))).toList();
            Thread.sleep(500);
            gate.release(100);
            assertEquals(1, first.get().duration(), 1e-9);
            for (int i = 0; i < others.size(); i++) {
                assertEquals(i + 2, others.get(i).get().duration(), 1e-9); // its own result
            }
        }
        assertEquals(List.of(1, 8, 2), batches);
    }

    @Test
    public void testLongRecordingsDoNotPileIntoOneBatch() throws Exception {
        gate = new Semaphore(0);
        try (var threads = Executors.newFixedThreadPool(5)) {
            var first = threads.submit(() -> run("a", 1));
            await(() -> batches.size() == 1);
            // 100 seconds are 4 chunks, so two fit in a batch of 8; 300 seconds are 10 and go alone.
            var others = new ArrayList<java.util.concurrent.Future<Transcription>>();
            for (int seconds : new int[] {100, 100, 100, 300}) {
                others.add(threads.submit(() -> run("b", seconds)));
                Thread.sleep(200); // in this order
            }
            gate.release(100);
            first.get();
            for (var other : others) {
                other.get();
            }
        }
        assertEquals(List.of(1, 2, 1, 1), batches);
    }

    @Test
    public void testAShortRecordingFillsTheBatchOfALongOne() throws Exception {
        gate = new Semaphore(0);
        try (var threads = Executors.newFixedThreadPool(4)) {
            var first = threads.submit(() -> run("a", 1));
            await(() -> batches.size() == 1);
            // 7 chunks, then 7 that do not fit beside them, then 1 that does.
            var others = new ArrayList<java.util.concurrent.Future<Transcription>>();
            for (int seconds : new int[] {200, 190, 1}) {
                others.add(threads.submit(() -> run("b", seconds)));
                Thread.sleep(200); // in this order
            }
            gate.release(2); // the first request, then the batch of the oldest and the short one
            first.get();
            assertEquals(1, others.get(2).get(10, TimeUnit.SECONDS).duration(), 1e-9);
            assertEquals(200, others.get(0).get(10, TimeUnit.SECONDS).duration(), 1e-9);
            // The short one did not wait for the recording that was ahead of it.
            assertFalse(others.get(1).isDone());
            gate.release();
            assertEquals(190, others.get(1).get().duration(), 1e-9);
        }
        assertEquals(List.of(1, 2, 1), batches);
    }

    @Test
    public void testAFailedBatchFailsItsRequestsAndNoOthers() {
        assertThrows(IllegalStateException.class, () -> run("boom", 1));
        assertEquals(1, run("fine", 1).duration(), 1e-9);
    }

    /** Transcribes {@code seconds} of silence as the resource does. */
    private Transcription run(String prompt, int seconds) {
        try (var place = service.admit()) {
            return place.transcribe(new float[seconds * 16000], new TranscriptionOptions("en", prompt, false));
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 1000 && !condition.getAsBoolean(); i++) {
            Thread.sleep(10);
        }
        assertTrue(condition.getAsBoolean());
    }

    @Test
    public void testJsonBodyIsNotAccepted() {
        given().contentType("application/json").body("{}").post(URL).then().statusCode(415);
    }

    @Test
    public void testTooManyRequests() {
        List<AsrService.Place> places = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            places.add(service.admit());
        }
        try {
            rejects(speech(), 429, "Too many");
        } finally {
            places.forEach(AsrService.Place::close);
        }
        speech().post(URL).then().statusCode(200);
    }

    @Test
    public void testTheModelIsListedOrUnavailable() {
        given().get("/v1/models").then().statusCode(200).body("data.id", hasItem("whisper"))
                .body("data.find { it.id == 'whisper' }.kind", equalTo("ASR"));
        service.use(null, "unknown");
        rejects(speech(), 503, "No speech-to-text model");
    }
}
