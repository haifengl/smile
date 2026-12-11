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

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import smile.chat.BlobStorageConfig;

/**
 * Built-in {@link BlobStoreProvider} for {@code smile.blob.storage=database}.
 *
 * @author Haifeng Li
 */
@ApplicationScoped
public class DatabaseBlobStoreProvider implements BlobStoreProvider {
    private final BlobStorageConfig config;

    /** @param config blob storage configuration. */
    @Inject
    public DatabaseBlobStoreProvider(BlobStorageConfig config) {
        this.config = config;
    }

    @Override
    public String name() {
        return "database";
    }

    @Override
    public BlobStore create() {
        long maxBytes = config.maxUploadBytes();
        if (maxBytes <= 0) {
            return new DatabaseBlobStore();
        }
        if (config.encryptionEnabled()
                && maxBytes <= Long.MAX_VALUE - EncryptingBlobStore.ENVELOPE_OVERHEAD_BYTES) {
            maxBytes += EncryptingBlobStore.ENVELOPE_OVERHEAD_BYTES;
        }
        return new DatabaseBlobStore(maxBytes);
    }
}
