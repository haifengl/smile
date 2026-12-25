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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class WavAudioTest {
    private static byte[] wav(int format, int channels, int rate, int bits, int dataBytes, Consumer<ByteBuffer> data) {
        ByteBuffer b = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + dataBytes);
        b.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        b.putShort((short) format).putShort((short) channels).putInt(rate);
        b.putInt(rate * channels * bits / 8).putShort((short) (channels * bits / 8)).putShort((short) bits);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(dataBytes);
        data.accept(b);
        return b.array();
    }

    @Test
    public void testDurationComesFromTheHeader() {
        assertEquals(2.0, WavAudio.duration(wav(1, 2, 8000, 16, 64000, b -> { })), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> WavAudio.duration(new byte[20]));
    }

    @Test
    public void testDecodesEveryEncodingAsTheSameValue() {
        byte[][] files = {
                wav(1, 1, 16000, 8, 1, b -> b.put((byte) 192)),
                wav(1, 1, 16000, 16, 2, b -> b.putShort((short) 16384)),
                wav(1, 1, 16000, 24, 3, b -> b.put((byte) 0).put((byte) 0).put((byte) 0x40)),
                wav(1, 1, 16000, 32, 4, b -> b.putInt(1 << 30)),
                wav(3, 1, 16000, 32, 4, b -> b.putFloat(0.5f)),
                wav(3, 1, 16000, 64, 8, b -> b.putDouble(0.5)),
        };
        for (byte[] file : files) {
            assertArrayEquals(new float[] {0.5f}, WavAudio.decode(file, 16000), 1e-6f);
        }
        byte[] negative = wav(1, 1, 16000, 24, 3, b -> b.put((byte) 0).put((byte) 0).put((byte) 0xC0));
        assertArrayEquals(new float[] {-0.5f}, WavAudio.decode(negative, 16000), 1e-6f);
    }

    @Test
    public void testAveragesChannels() {
        byte[] stereo = wav(3, 2, 16000, 32, 16, b -> b.putFloat(1f).putFloat(0f).putFloat(-0.5f).putFloat(-0.5f));
        assertArrayEquals(new float[] {0.5f, -0.5f}, WavAudio.decode(stereo, 16000), 1e-6f);
    }

    @Test
    public void testResamplingKeepsAToneAndRemovesWhatCannotBeRepresented() {
        for (int rate : new int[] {8000, 44100, 48000}) {
            float[] tone = tone(1000, rate);
            float[] out = WavAudio.resample(tone, rate, 16000);
            assertEquals(16000, out.length, "from " + rate);
            float[] expected = tone(1000, 16000);
            // The filter has no full support at the two ends.
            for (int i = 100; i < out.length - 100; i++) {
                assertEquals(expected[i], out[i], 0.01f, "from " + rate + " at " + i);
            }
        }
        // 12 kHz is above the Nyquist frequency of 16 kHz audio and must not alias down to 4 kHz.
        float[] out = WavAudio.resample(tone(12000, 48000), 48000, 16000);
        for (int i = 100; i < out.length - 100; i++) {
            assertEquals(0f, out[i], 0.01f);
        }
    }

    private static float[] tone(double hz, int rate) {
        float[] x = new float[rate];
        for (int i = 0; i < rate; i++) {
            x[i] = (float) (0.5 * Math.sin(2 * Math.PI * hz * i / rate));
        }
        return x;
    }

    @Test
    public void testRejectsBadFiles() {
        byte[][] files = {
                new byte[0],
                "not a wav file at all".getBytes(StandardCharsets.US_ASCII),
                wav(6, 1, 16000, 8, 1, b -> b.put((byte) 0)),                 // A-law
                wav(1, 0, 16000, 16, 2, b -> b.putShort((short) 0)),          // no channel
                wav(1, 1, 1, 16, 2, b -> b.putShort((short) 0)),              // rate too low to resample
                wav(1, 1, -1, 16, 2, b -> b.putShort((short) 0)),
                wav(3, 1, 16000, 32, 4, b -> b.putFloat(Float.NaN)),
        };
        for (byte[] file : files) {
            assertThrows(IllegalArgumentException.class, () -> WavAudio.decode(file, 16000));
        }
    }

    @Test
    public void testReadsWhatATruncatedFileHas() {
        byte[] file = wav(1, 1, 16000, 16, 4, b -> b.putShort((short) 16384).putShort((short) 0));
        ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).putInt(40, -1); // data size unknown
        assertArrayEquals(new float[] {0.5f, 0f}, WavAudio.decode(file, 16000), 1e-6f);
    }
}
