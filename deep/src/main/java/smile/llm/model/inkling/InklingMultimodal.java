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
package smile.llm.model.inkling;

import smile.deep.tensor.Tensor;
import smile.llm.engine.MultimodalPrompt;

/**
 * An Inkling-2 prompt with its images preprocessed: the token ids (every image placeholder expanded to one token per
 * 40x40 tile) and the tiles the vision tower encodes at the start of prefill.
 *
 * @param inputIds expanded prompt token ids.
 * @param pixels   tiles of all images back to back {@code [N, 40, 40, 3]} float32 on the CPU, or {@code null}.
 * @param grids    one {@code (1, rows, cols)} tile grid per image, in prompt order.
 * @param cacheKey the ids the prefix cache keys the prompt by: {@code inputIds} with every image placeholder replaced by a
 *                 negative id derived from the image's content and the tile's position, so two prompts share a cached
 *                 prefix only when their images are identical (the placeholder id is the same for every image).
 *
 * @author Haifeng Li
 */
public record InklingMultimodal(int[] inputIds, Tensor pixels, int[][] grids, int[] cacheKey) implements MultimodalPrompt {
    /**
     * Creates a prompt keyed by its plain ids (no image-aware prefix reuse).
     *
     * @param inputIds expanded prompt token ids.
     * @param pixels   tiles of all images back to back {@code [N, 40, 40, 3]} float32 on the CPU, or {@code null}.
     * @param grids    one {@code (1, rows, cols)} tile grid per image, in prompt order.
     */
    public InklingMultimodal(int[] inputIds, Tensor pixels, int[][] grids) {
        this(inputIds, pixels, grids, inputIds);
    }

    @Override
    public boolean hasVision() {
        return pixels != null;
    }

    /** Releases the CPU tiles. */
    public void close() {
        if (pixels != null) {
            pixels.close();
        }
    }

    /**
     * The prefix-cache key of an expanded prompt: every image placeholder becomes a negative id derived from the image's
     * content key and the position inside the image. Text ids are never negative, so keys of text and image tokens cannot
     * collide.
     *
     * @param ids     the expanded prompt ids.
     * @param imageId the image placeholder id.
     * @param grids   one {@code (1, rows, cols)} grid per image, in prompt order ({@code rows * cols} placeholders each).
     * @param keys    one content key per image (see {@link #imageKey}), at least 8 hex characters each.
     * @return the key, as long as {@code ids}.
     */
    static int[] mediaCacheKey(int[] ids, int imageId, int[][] grids, String[] keys) {
        int[] out = ids.clone();
        int img = 0;
        int j = 0;
        for (int i = 0; i < out.length; i++) {
            if (ids[i] != imageId) {
                continue;
            }
            while (img < grids.length && j >= grids[img][1] * grids[img][2]) {
                img++;
                j = 0;
            }
            int seed = img < keys.length ? (int) Long.parseLong(keys[img].substring(0, 8), 16) : 0;
            int h = seed ^ (j * 0x9E3779B1);
            h ^= h >>> 15;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            out[i] = ~(h & 0x7fffffff);
            j++;
        }
        return out;
    }

    /**
     * The content key of an image: SHA-256 over its tile grid and tile values, as hex.
     *
     * @param pixels the image's tiles, float32 on the CPU.
     * @param grid   the image's tile grid.
     * @return the key.
     */
    static String imageKey(Tensor pixels, int[] grid) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (int v : grid) {
                md.update((byte) (v >>> 24));
                md.update((byte) (v >>> 16));
                md.update((byte) (v >>> 8));
                md.update((byte) v);
            }
            float[] px = pixels.floatArray();
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(1 << 16);
            for (int i = 0; i < px.length; ) {
                buf.clear();
                for (; i < px.length && buf.remaining() >= 4; i++) {
                    buf.putFloat(px[i]);
                }
                md.update(buf.array(), 0, buf.position());
            }
            return java.util.HexFormat.of().formatHex(md.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
