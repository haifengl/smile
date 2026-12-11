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
package smile.chat.blob;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import io.quarkus.narayana.jta.QuarkusTransaction;
import smile.chat.ConversationBlob;

/**
 * Relational database-backed {@link BlobStore} storing attachment bytes in
 * {@link ConversationBlob}. Activated via {@code smile.blob.storage=database}.
 *
 * @author Haifeng Li
 */
public class DatabaseBlobStore implements BlobStore {
    private static final long DEFAULT_MAX_BYTES = 25L * 1024 * 1024;
    private final long maxBytes;

    /** Creates a database blob store with the default per-object size cap. */
    public DatabaseBlobStore() {
        this(DEFAULT_MAX_BYTES);
    }

    /**
     * Creates a database blob store with an explicit per-object size cap.
     *
     * @param maxBytes maximum allowed blob size in bytes.
     */
    public DatabaseBlobStore(long maxBytes) {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("maxBytes must be positive: " + maxBytes);
        }
        this.maxBytes = maxBytes;
    }

    @Override
    public void put(String key, byte[] data, String contentType) throws IOException {
        BlobKeys.validateKey(key);
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (data.length > maxBytes) {
            throw new IOException("Blob exceeds maximum size of " + maxBytes + " bytes");
        }
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                ConversationBlob existing = ConversationBlob.findById(key);
                if (existing != null) {
                    existing.contentType = contentType;
                    existing.data = data.clone();
                } else {
                    ConversationBlob blob = new ConversationBlob();
                    blob.storageKey = key;
                    blob.contentType = contentType;
                    blob.data = data.clone();
                    blob.persist();
                }
            });
        } catch (RuntimeException e) {
            throw new IOException("Failed to persist database blob: " + key, e);
        }
    }

    @Override
    public void put(String key, InputStream data, long length, String contentType) throws IOException {
        BlobKeys.validateKey(key);
        if (data == null) {
            throw new IllegalArgumentException("data must not be null");
        }
        if (length > maxBytes) {
            throw new IOException("Blob exceeds maximum size of " + maxBytes + " bytes");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = data.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Blob exceeds maximum size of " + maxBytes + " bytes");
            }
            out.write(buf, 0, n);
        }
        put(key, out.toByteArray(), contentType);
    }

    @Override
    public Optional<byte[]> get(String key) throws IOException {
        BlobKeys.validateKey(key);
        try {
            return QuarkusTransaction.requiringNew().call(() -> {
                ConversationBlob blob = ConversationBlob.findById(key);
                if (blob == null || blob.data == null) {
                    return Optional.empty();
                }
                return Optional.of(blob.data.clone());
            });
        } catch (RuntimeException e) {
            throw new IOException("Failed to read database blob: " + key, e);
        }
    }

    @Override
    public void delete(String key) throws IOException {
        BlobKeys.validateKey(key);
        try {
            QuarkusTransaction.requiringNew().run(() -> ConversationBlob.deleteById(key));
        } catch (RuntimeException e) {
            throw new IOException("Failed to delete database blob: " + key, e);
        }
    }

    @Override
    public void deletePrefix(String prefix) throws IOException {
        if (prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("prefix must not be blank");
        }
        String escaped = prefix
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        try {
            QuarkusTransaction.requiringNew().run(() ->
                    ConversationBlob.delete("storageKey LIKE ?1 ESCAPE '\\'", escaped + "%"));
        } catch (RuntimeException e) {
            throw new IOException("Failed to delete database blobs for prefix: " + prefix, e);
        }
    }
}
