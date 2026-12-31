/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.mistral;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import smile.llm.engine.MultimodalPrompt;

/**
 * A Mistral 5 prompt with images.
 *
 * @author Haifeng Li
 */
public final class Mistral5Multimodal implements MultimodalPrompt {
    private final int[] inputIds;
    private final int[] cacheKey;
    private final List<Mistral5ImageProcessor.Pixels> images;

    private Mistral5Multimodal(int[] inputIds, int[] cacheKey, List<Mistral5ImageProcessor.Pixels> images) {
        this.inputIds = inputIds;
        this.cacheKey = cacheKey;
        this.images = images;
    }

    /**
     * The prompt, with its cache key: every image token becomes a negative id derived from the image's content and its
     * place in the image, so two prompts share a cached prefix only when their images are the same.
     *
     * @param inputIds the token ids, one image token per image feature.
     * @param image    the id of an image token.
     * @param images   the preprocessed images in the order of their tokens.
     */
    static Mistral5Multimodal of(int[] inputIds, int image, List<Mistral5ImageProcessor.Pixels> images) {
        int[] key = inputIds.clone();
        int at = 0;
        for (var pixels : images) {
            int seed = digest(pixels);
            for (int j = 0; j < pixels.features(); j++) {
                while (inputIds[at] != image) {
                    at++;
                }
                int h = seed ^ (j * 0x9E3779B1);
                h ^= h >>> 15;
                h *= 0x85EBCA6B;
                h ^= h >>> 13;
                key[at++] = ~(h & 0x7fffffff);
            }
        }
        return new Mistral5Multimodal(inputIds, key, List.copyOf(images));
    }

    private static int digest(Mistral5ImageProcessor.Pixels image) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            ByteBuffer bytes = ByteBuffer.allocate(8 + 4 * image.pixels().length);
            bytes.putInt(image.width()).putInt(image.height());
            bytes.asFloatBuffer().put(image.pixels());
            sha.update(bytes.array());
            return ByteBuffer.wrap(sha.digest()).getInt();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public int[] inputIds() {
        return inputIds;
    }

    @Override
    public int[] cacheKey() {
        return cacheKey;
    }

    @Override
    public boolean hasVision() {
        return !images.isEmpty();
    }

    /** The preprocessed images. */
    List<Mistral5ImageProcessor.Pixels> images() {
        return images;
    }
}
