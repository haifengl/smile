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

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import io.quarkus.arc.profile.UnlessBuildProfile;
import io.smallrye.common.annotation.Blocking;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.RestForm;
import org.jboss.resteasy.reactive.multipart.FileUpload;
import smile.asr.Transcription;
import smile.asr.TranscriptionOptions;
import smile.asr.audio.LogMelSpectrogram;
import smile.asr.audio.WavAudio;
import tools.jackson.databind.ObjectMapper;

/**
 * The OpenAI-compatible transcription API, {@code POST /v1/audio/transcriptions}.
 * Audio is WAV. Neither the audio nor the text is logged.
 *
 * @author Haifeng Li
 */
@UnlessBuildProfile("micro")
@Path("/v1/audio/transcriptions")
public class TranscriptionResource {
    private static final Logger logger = Logger.getLogger(TranscriptionResource.class);
    private static final List<String> FORMATS = List.of("json", "text", "verbose_json", "srt", "vtt");

    @Inject
    AsrService service;

    @Inject
    AsrServiceConfig config;

    @Inject
    ObjectMapper objectMapper;

    /**
     * Transcribes an audio file.
     *
     * @param file the WAV file.
     * @param model the model, which must be the one served.
     * @param language the ISO 639 code of the spoken language, detected if absent.
     * @param prompt earlier text or words to expect.
     * @param responseFormat {@code json} (default), {@code text}, {@code verbose_json}, {@code srt} or {@code vtt}.
     * @param temperature only 0 is supported.
     * @param stream whether to send server-sent events; only with {@code json}.
     * @param granularities {@code segment}, with {@code verbose_json}.
     * @param include not supported.
     * @return the transcription.
     */
    @POST
    @Consumes(MediaType.MULTIPART_FORM_DATA)
    @Blocking
    public Response transcribe(@RestForm("file") FileUpload file,
                               @RestForm("model") String model,
                               @RestForm("language") String language,
                               @RestForm("prompt") String prompt,
                               @RestForm("response_format") String responseFormat,
                               @RestForm("temperature") String temperature,
                               @RestForm("stream") String stream,
                               @RestForm("timestamp_granularities[]") List<String> granularities,
                               @RestForm("include[]") List<String> include) {
        var speech = service.model();
        if (model == null || model.isBlank()) {
            throw new BadRequestException("model is required");
        }
        if (!model.equals(service.modelName())) {
            throw new NotFoundException("The model '" + model + "' does not exist");
        }
        if (file == null) {
            throw new BadRequestException("file is required");
        }
        String format = responseFormat == null || responseFormat.isBlank() ? "json" : responseFormat;
        if (!FORMATS.contains(format)) {
            throw new BadRequestException("response_format must be one of " + String.join(", ", FORMATS));
        }
        if (temperature != null && !temperature.isBlank() && !isZero(temperature)) {
            throw new BadRequestException("Only temperature 0 is supported");
        }
        boolean streaming = flag(stream);
        if (streaming && !format.equals("json")) {
            throw new BadRequestException("stream is only supported with response_format json");
        }
        if (include != null && !include.isEmpty()) {
            throw new BadRequestException("include is not supported");
        }
        if (granularities != null && !granularities.isEmpty()) {
            if (!format.equals("verbose_json")) {
                throw new BadRequestException("timestamp_granularities needs response_format verbose_json");
            }
            if (!granularities.stream().allMatch("segment"::equals)) {
                throw new BadRequestException("Only the segment timestamp granularity is supported");
            }
        }
        String code = language == null || language.isBlank() ? null : language.strip().toLowerCase(Locale.ROOT);
        if (code != null && !speech.languages().contains(code)) {
            throw new BadRequestException("Unsupported language: " + language);
        }
        if (file.size() > config.maxUploadBytes()) {
            throw new WebApplicationException("The file is larger than " + config.maxUploadBytes() + " bytes", 413);
        }
        var options = new TranscriptionOptions(code, prompt,
                format.equals("verbose_json") || format.equals("srt") || format.equals("vtt"));

        // A place is taken before the audio is read, which bounds the memory of waiting requests.
        var place = service.admit();
        boolean handedOver = false;
        try {
            float[] pcm = read(file);
            if (streaming) {
                Response response = Response.ok(events(place, pcm, options))
                        .type(MediaType.SERVER_SENT_EVENTS)
                        .header("Cache-Control", "no-cache")
                        .build();
                handedOver = true;
                return response;
            }

            Transcription result = place.transcribe(pcm, options);
            return switch (format) {
                case "text" -> text(result.text() + "\n", "text/plain");
                case "srt" -> text(TranscriptionFormats.srt(result.segments()), "application/x-subrip");
                case "vtt" -> text(TranscriptionFormats.vtt(result.segments()), "text/vtt");
                case "verbose_json" -> json(TranscriptionFormats.Verbose.of(result));
                default -> json(new TranscriptionFormats.Json(result.text(), TranscriptionFormats.Usage.of(result)));
            };
        } finally {
            if (!handedOver) place.close();
        }
    }

    /** Reads the upload, refusing what is not WAV or too long. */
    private float[] read(FileUpload file) {
        try {
            byte[] data = Files.readAllBytes(file.uploadedFile());
            double duration = WavAudio.duration(data);
            if (duration > config.maxDurationSeconds()) {
                throw new BadRequestException("The recording is longer than " + config.maxDurationSeconds() + " seconds");
            }
            float[] pcm = WavAudio.decode(data, LogMelSpectrogram.SAMPLE_RATE);
            if (pcm.length == 0) {
                throw new BadRequestException("The recording is empty");
            }
            return pcm;
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Audio must be a WAV file (PCM or float): " + e.getMessage());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private StreamingOutput events(AsrService.Place place, float[] pcm, TranscriptionOptions options) {
        return out -> {
            try (place) {
                Transcription result = place.run(m -> m.transcribe(pcm, options,
                        delta -> send(out, new TranscriptionFormats.Delta("transcript.text.delta", delta))));
                send(out, new TranscriptionFormats.Done("transcript.text.done", result.text(),
                        TranscriptionFormats.Usage.of(result)));
            } catch (UncheckedIOException e) {
                logger.debug("The client of a transcription stream went away");
            } catch (RuntimeException e) {
                logger.error("Transcription failed", e);
                send(out, new TranscriptionFormats.Error("error", "server_error", "Transcription failed"));
            }
        };
    }

    private void send(OutputStream out, Object event) {
        try {
            out.write(("data: " + objectMapper.writeValueAsString(event) + "\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            // Ends the decode: nobody reads the rest.
            throw new UncheckedIOException(e);
        }
    }

    private Response json(Object body) {
        return Response.ok(objectMapper.writeValueAsString(body), MediaType.APPLICATION_JSON).build();
    }

    private static Response text(String body, String type) {
        return Response.ok(body, type + ";charset=utf-8").build();
    }

    private static boolean isZero(String value) {
        try {
            return Double.parseDouble(value) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean flag(String value) {
        if (value == null || value.isBlank() || value.equalsIgnoreCase("false")) return false;
        if (value.equalsIgnoreCase("true")) return true;
        throw new BadRequestException("stream must be true or false");
    }
}
