/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.deep.tensor;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Safetensors files are untrusted input: malformed headers must be rejected with
 * an {@link IOException}, never crash the JVM, allocate unbounded memory or read
 * out of bounds.
 */
public class SafeTensorsHardeningTest {
    @TempDir
    Path tempDir;

    /** Builds a file from a JSON header and a data block. */
    private Path file(String name, String json, byte[] data) throws IOException {
        byte[] h = json.getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(8 + h.length + data.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putLong(h.length).put(h).put(data);
        Path p = tempDir.resolve(name);
        Files.write(p, b.array());
        return p;
    }

    private void rejected(String name, String json, int dataBytes) throws IOException {
        Path p = file(name, json, new byte[dataBytes]);
        assertThrows(IOException.class, () -> SafeTensors.read(p.toString(), Device.CPU()), name);
        assertThrows(IOException.class, () -> SafeTensors.listTensors(p.toString()), name);
    }

    @Test
    public void testGivenMalformedHeadersWhenReadThenIOException() throws Exception {
        rejected("oob", "{\"a\":{\"dtype\":\"F32\",\"shape\":[4],\"data_offsets\":[0,16]}}", 8);
        rejected("size", "{\"a\":{\"dtype\":\"F32\",\"shape\":[4],\"data_offsets\":[0,8]}}", 8);
        rejected("neg", "{\"a\":{\"dtype\":\"F32\",\"shape\":[-1],\"data_offsets\":[0,0]}}", 0);
        rejected("overflow", "{\"a\":{\"dtype\":\"F32\",\"shape\":[4294967296,4294967296,4],\"data_offsets\":[0,0]}}", 0);
        rejected("dtype", "{\"a\":{\"dtype\":\"C64\",\"shape\":[1],\"data_offsets\":[0,8]}}", 8);
        rejected("overlap", "{\"a\":{\"dtype\":\"U8\",\"shape\":[4],\"data_offsets\":[0,4]},"
                + "\"b\":{\"dtype\":\"U8\",\"shape\":[4],\"data_offsets\":[2,6]}}", 6);
        rejected("hole", "{\"a\":{\"dtype\":\"U8\",\"shape\":[2],\"data_offsets\":[0,2]},"
                + "\"b\":{\"dtype\":\"U8\",\"shape\":[2],\"data_offsets\":[4,6]}}", 6);
        rejected("trailing", "{\"a\":{\"dtype\":\"U8\",\"shape\":[2],\"data_offsets\":[0,2]}}", 5);
        rejected("dup", "{\"a\":{\"dtype\":\"U8\",\"shape\":[1],\"data_offsets\":[0,1]},"
                + "\"a\":{\"dtype\":\"U8\",\"shape\":[1],\"data_offsets\":[0,1]}}", 1);
        rejected("notobj", "[1,2]", 0);
        rejected("nometa", "{\"__metadata__\":{\"k\":3}}", 0);
        rejected("deep", "{\"__metadata__\":" + "{\"k\":".repeat(40) + "\"v\"" + "}".repeat(40) + "}", 0);
        rejected("rank", "{\"a\":{\"dtype\":\"U8\",\"shape\":[" + "1,".repeat(40) + "1],\"data_offsets\":[0,1]}}", 1);
    }

    @Test
    public void testGivenBadPrefixWhenReadThenIOException() throws Exception {
        Path tiny = tempDir.resolve("tiny");
        Files.write(tiny, new byte[3]);
        assertThrows(IOException.class, () -> SafeTensors.read(tiny.toString(), Device.CPU()));

        ByteBuffer huge = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        huge.putLong(Long.MAX_VALUE);
        Path p = tempDir.resolve("huge");
        Files.write(p, huge.array());
        assertThrows(IOException.class, () -> SafeTensors.read(p.toString(), Device.CPU()));

        ByteBuffer big = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        big.putLong(1_000_000_000L);  // longer than the file
        Path q = tempDir.resolve("big");
        Files.write(q, big.array());
        assertThrows(IOException.class, () -> SafeTensors.read(q.toString(), Device.CPU()));

        // invalid UTF-8 in the header
        byte[] h = {'{', (byte) 0xff, (byte) 0xfe, '}'};
        ByteBuffer bad = ByteBuffer.allocate(8 + h.length).order(ByteOrder.LITTLE_ENDIAN);
        bad.putLong(h.length).put(h);
        Path r = tempDir.resolve("utf8");
        Files.write(r, bad.array());
        assertThrows(IOException.class, () -> SafeTensors.read(r.toString(), Device.CPU()));
    }

    @Test
    public void testGivenMutatedFilesWhenReadThenNeverCrash() throws Exception {
        Path src = tempDir.resolve("good.safetensors");
        new SafeTensors(Map.of(
                "w", Tensor.of(new float[]{1, 2, 3, 4, 5, 6}, 2, 3),
                "b", Tensor.of(new float[]{7, 8}, 2)), Map.of("format", "pt")).write(src.toString());
        byte[] good = Files.readAllBytes(src);
        assertEquals(2, SafeTensors.read(src.toString(), Device.CPU()).tensors().size());

        int headerLen = (int) ByteBuffer.wrap(good).order(ByteOrder.LITTLE_ENDIAN).getLong();
        int n = Integer.getInteger("smile.fuzz.iterations", 100_000);
        Random rnd = new Random(42);
        Path m = tempDir.resolve("mutant.safetensors");
        int accepted = 0;
        for (int i = 0; i < n; i++) {
            byte[] b = good.clone();
            int k = 1 + rnd.nextInt(4);
            for (int j = 0; j < k; j++) {
                // bias mutations to the prefix and header, where the parser's decisions are
                int pos = rnd.nextInt(3) == 0 ? rnd.nextInt(b.length) : rnd.nextInt(8 + headerLen);
                switch (rnd.nextInt(3)) {
                    case 0 -> b[pos] = (byte) rnd.nextInt(256);
                    case 1 -> b[pos] ^= (byte) (1 << rnd.nextInt(8));
                    default -> b[pos] = (byte) "0123456789[]{},\":-".charAt(rnd.nextInt(18));
                }
            }
            if (rnd.nextInt(10) == 0) {
                b = java.util.Arrays.copyOf(b, rnd.nextInt(b.length + 1));
            }
            Files.write(m, b);
            try {
                SafeTensors st = SafeTensors.read(m.toString(), Device.CPU());
                accepted++;
                st.tensors().values().forEach(Tensor::close);
            } catch (IOException expected) {
                // rejected cleanly
            }
        }
        assertTrue(accepted < n);
    }
}
