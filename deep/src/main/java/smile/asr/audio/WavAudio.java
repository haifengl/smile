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
package smile.asr.audio;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Decodes WAV (RIFF) audio into mono float samples in [-1, 1].
 * <p>
 * Supported encodings are integer PCM of 8, 16, 24 and 32 bits and IEEE float of
 * 32 and 64 bits, also in the extensible format. Channels are averaged, and the
 * signal is resampled with a windowed-sinc filter if the file has another rate
 * than the requested one.
 *
 * @author Haifeng Li
 */
public final class WavAudio {
    private static final int PCM = 1;
    private static final int IEEE_FLOAT = 3;
    private static final int EXTENSIBLE = 0xFFFE;
    /** The accepted sampling rates. The lower bound limits how much upsampling can grow the signal. */
    private static final int MIN_RATE = 4000;
    private static final int MAX_RATE = 384_000;
    private static final int MAX_CHANNELS = 32;
    /** Zero crossings of the sinc filter on each side. */
    private static final int ZEROS = 16;

    private WavAudio() {
    }

    /**
     * Reads a WAV file.
     *
     * @param path the file.
     * @param rate the sampling rate of the result.
     * @return mono samples at {@code rate}.
     * @throws IOException if the file cannot be read.
     * @throws IllegalArgumentException if it is not a supported WAV file.
     */
    public static float[] read(Path path, int rate) throws IOException {
        return decode(Files.readAllBytes(path), rate);
    }

    /**
     * Decodes the content of a WAV file.
     *
     * @param data the file content.
     * @param rate the sampling rate of the result.
     * @return mono samples at {@code rate}.
     * @throws IllegalArgumentException if it is not a supported WAV file.
     */
    public static float[] decode(byte[] data, int rate) {
        Format format = parse(data);
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int bits = format.bits(), channels = format.channels();
        boolean floating = format.floating();
        int width = bits / 8;
        int frames = format.frames();
        float[] mono = new float[frames];
        for (int i = 0; i < frames; i++) {
            double sum = 0;
            for (int c = 0; c < channels; c++) {
                int at = format.offset() + (i * channels + c) * width;
                sum += floating
                        ? (bits == 32 ? buffer.getFloat(at) : buffer.getDouble(at))
                        : integerSample(buffer, at, bits);
            }
            float value = (float) (sum / channels);
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("WAV file has a sample that is not finite");
            }
            mono[i] = value;
        }
        return resample(mono, format.rate(), rate);
    }

    /**
     * Returns the length of a recording from the header, without decoding it, so
     * that a long one can be refused before its samples take memory.
     *
     * @param data the file content.
     * @return the duration in seconds.
     * @throws IllegalArgumentException if it is not a supported WAV file.
     */
    public static double duration(byte[] data) {
        Format format = parse(data);
        return (double) format.frames() / format.rate();
    }

    /** What the header says, and where the samples are. */
    private record Format(boolean floating, int channels, int rate, int bits, int offset, int frames) { }

    private static Format parse(byte[] data) {
        ByteBuffer buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data.length < 12 || !"RIFF".equals(id(data, 0)) || !"WAVE".equals(id(data, 8))) {
            throw new IllegalArgumentException("Not a WAV file");
        }

        int format = 0, channels = 0, sourceRate = 0, bits = 0;
        int offset = -1, length = 0;
        long pos = 12;
        while (pos + 8 <= data.length) {
            int at = (int) pos;
            String chunk = id(data, at);
            long size = Integer.toUnsignedLong(buffer.getInt(at + 4));
            // A truncated or streamed file may declare more bytes than it has.
            int available = (int) Math.min(size, data.length - at - 8);
            if ("fmt ".equals(chunk)) {
                if (available < 16) {
                    throw new IllegalArgumentException("WAV fmt chunk is too short");
                }
                format = buffer.getShort(at + 8) & 0xFFFF;
                channels = buffer.getShort(at + 10) & 0xFFFF;
                sourceRate = buffer.getInt(at + 12);
                bits = buffer.getShort(at + 22) & 0xFFFF;
                if (format == EXTENSIBLE && available >= 26) {
                    format = buffer.getShort(at + 32) & 0xFFFF;
                }
            } else if ("data".equals(chunk)) {
                offset = at + 8;
                length = available;
            }
            pos += 8 + size + (size & 1);
        }

        if (format == 0 || offset < 0) {
            throw new IllegalArgumentException("WAV file has no fmt or data chunk");
        }
        boolean integer = format == PCM && (bits == 8 || bits == 16 || bits == 24 || bits == 32);
        boolean floating = format == IEEE_FLOAT && (bits == 32 || bits == 64);
        if (!integer && !floating) {
            throw new IllegalArgumentException("Unsupported WAV encoding: format " + format + ", " + bits + " bits");
        }
        if (channels < 1 || channels > MAX_CHANNELS) {
            throw new IllegalArgumentException("Unsupported number of WAV channels: " + channels);
        }
        if (sourceRate < MIN_RATE || sourceRate > MAX_RATE) {
            throw new IllegalArgumentException("Unsupported WAV sampling rate: " + sourceRate);
        }

        return new Format(floating, channels, sourceRate, bits, offset, length / (bits / 8 * channels));
    }

    private static double integerSample(ByteBuffer buffer, int at, int bits) {
        return switch (bits) {
            case 8 -> ((buffer.get(at) & 0xFF) - 128) / 128.0; // 8-bit PCM is unsigned
            case 16 -> buffer.getShort(at) / 32768.0;
            case 24 -> ((buffer.get(at) & 0xFF) | ((buffer.get(at + 1) & 0xFF) << 8) | (buffer.get(at + 2) << 16))
                    / 8388608.0;
            default -> buffer.getInt(at) / 2147483648.0;
        };
    }

    /**
     * Resamples a signal with a Hann-windowed sinc low-pass filter.
     *
     * @param input the samples.
     * @param from the sampling rate of the input.
     * @param to the sampling rate of the output.
     * @return the resampled signal, the input itself if the rates are equal.
     */
    static float[] resample(float[] input, int from, int to) {
        if (from == to) {
            return input;
        }
        long length = (long) input.length * to / from;
        if (length > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("Audio is too long to resample");
        }
        float[] output = new float[(int) length];
        double step = (double) from / to;
        // Cut off just below the lower Nyquist frequency, relative to the input rate.
        double cutoff = 0.95 * Math.min(1.0, (double) to / from);
        double radius = ZEROS / cutoff;
        for (int i = 0; i < output.length; i++) {
            double center = i * step;
            int first = Math.max(0, (int) Math.ceil(center - radius));
            int last = Math.min(input.length - 1, (int) Math.floor(center + radius));
            double sum = 0;
            for (int n = first; n <= last; n++) {
                double x = center - n;
                double phase = Math.PI * cutoff * x;
                double sinc = phase == 0 ? 1.0 : Math.sin(phase) / phase;
                double window = 0.5 + 0.5 * Math.cos(Math.PI * x / radius);
                sum += input[n] * cutoff * sinc * window;
            }
            output[i] = (float) sum;
        }
        return output;
    }

    private static String id(byte[] data, int at) {
        return new String(data, at, 4, StandardCharsets.ISO_8859_1);
    }
}
