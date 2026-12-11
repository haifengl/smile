/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE Serve is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package smile.chat.blob;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for the built-in {@link DatabaseBlobStore} fallback backend.
 */
@QuarkusTest
public class DatabaseBlobStoreTest {

    @Test
    public void testPutGetOverwriteDeleteAndDeletePrefix() throws Exception {
        DatabaseBlobStore store = new DatabaseBlobStore(1024 * 1024);
        String k1 = "users/u1/conv_1/msg_1/11111111-1111-1111-1111-111111111111";
        String k2 = "users/u1/conv_1/msg_2/22222222-2222-2222-2222-222222222222";
        String other = "users/u2/conv_9/msg_1/33333333-3333-3333-3333-333333333333";

        byte[] payload1 = "hello-db-blob".getBytes(StandardCharsets.UTF_8);
        store.put(k1, payload1, "text/plain");
        assertArrayEquals(payload1, store.get(k1).orElseThrow());

        // Overwrite via InputStream
        byte[] payload1v2 = "updated-db-blob".getBytes(StandardCharsets.UTF_8);
        store.put(k1, new ByteArrayInputStream(payload1v2), payload1v2.length, "text/plain");
        assertArrayEquals(payload1v2, store.get(k1).orElseThrow());

        store.put(k2, "second".getBytes(StandardCharsets.UTF_8), "text/plain");
        store.put(other, "keep".getBytes(StandardCharsets.UTF_8), "text/plain");

        store.deletePrefix("users/u1/conv_1/");
        assertEquals(Optional.empty(), store.get(k1));
        assertEquals(Optional.empty(), store.get(k2));
        assertArrayEquals("keep".getBytes(StandardCharsets.UTF_8), store.get(other).orElseThrow());

        store.delete(other);
        assertEquals(Optional.empty(), store.get(other));
    }
}
