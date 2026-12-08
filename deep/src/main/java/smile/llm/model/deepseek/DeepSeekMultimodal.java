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
package smile.llm.model.deepseek;

import java.util.List;
import smile.llm.engine.MultimodalPrompt;

/**
 * A DeepSeek-V4.1 prompt with its images preprocessed. Every image takes a span of positions in the prompt,
 * {@code START, (IMAGE x nLlmW, NEWLINE) x nLlmH, END}, all carrying the image token id in {@code inputIds}; the
 * parallel {@code tokenTypes} tell them apart ({@link #TEXT} elsewhere).
 *
 * @param inputIds   the expanded prompt ids.
 * @param tokenTypes one type per position: {@link #TEXT}, {@link #IMAGE_START}, {@link #IMAGE}, {@link #IMAGE_NEWLINE}
 *                   or {@link #IMAGE_END}.
 * @param images     the images in prompt order.
 * @param cacheKey   the ids the prefix cache keys the prompt by: image positions replaced by negative ids derived
 *                   from the image's content and the position in its span.
 *
 * @author Haifeng Li
 */
public record DeepSeekMultimodal(int[] inputIds, byte[] tokenTypes, List<Image> images, int[] cacheKey)
        implements MultimodalPrompt {
    /** A text position. */
    public static final byte TEXT = -1;
    /** The first position of an image span. */
    public static final byte IMAGE_START = 0;
    /** A position that takes one aligner row. */
    public static final byte IMAGE = 1;
    /** The position that ends a row of an image. */
    public static final byte IMAGE_NEWLINE = 2;
    /** The last position of an image span. */
    public static final byte IMAGE_END = 3;

    /**
     * An image of the prompt.
     *
     * @param start   position of the first token of its span.
     * @param patches the preprocessed patches.
     */
    public record Image(int start, DeepSeekImageProcessor.Patches patches) {
        /**
         * Returns the number of positions in the image span.
         *
         * @return span length in tokens.
         */
        public int length() {
            return patches.tokens();
        }
    }

    /**
     * Expands every image token of an encoded prompt into its image's span.
     *
     * @param ids          the prompt ids, one image token per image.
     * @param imageTokenId the image token id.
     * @param patches      the images in prompt order.
     * @param maxSeqLen    the longest prompt allowed.
     * @return the expanded prompt.
     */
    static DeepSeekMultimodal expand(int[] ids, int imageTokenId, List<DeepSeekImageProcessor.Patches> patches,
                                     int maxSeqLen) {
        int total = ids.length;
        for (var p : patches) {
            total += p.tokens() - 1;
        }
        if (total > maxSeqLen) {
            throw new IllegalArgumentException("the prompt (" + total + " tokens with its images) is longer than max_seq_len");
        }
        int[] out = new int[total];
        byte[] types = new byte[total];
        java.util.Arrays.fill(types, TEXT);
        List<Image> images = new java.util.ArrayList<>();
        int at = 0, next = 0;
        for (int id : ids) {
            if (id != imageTokenId) {
                out[at++] = id;
                continue;
            }
            var p = patches.get(next++);
            byte[] span = spanTypes(p.nLlmH(), p.nLlmW());
            images.add(new Image(at, p));
            for (byte t : span) {
                types[at] = t;
                out[at++] = imageTokenId;
            }
        }
        return new DeepSeekMultimodal(out, types, images, mediaCacheKey(out, images));
    }

    @Override
    public boolean hasVision() {
        return !images.isEmpty();
    }

    /**
     * The type of every position of an image span.
     *
     * @param nLlmH token rows.
     * @param nLlmW token columns.
     * @return the types, {@code numImageTokens(nLlmH, nLlmW)} of them.
     */
    static byte[] spanTypes(int nLlmH, int nLlmW) {
        byte[] t = new byte[DeepSeekImageProcessor.numImageTokens(nLlmH, nLlmW)];
        int i = 0;
        t[i++] = IMAGE_START;
        for (int r = 0; r < nLlmH; r++) {
            for (int c = 0; c < nLlmW; c++) {
                t[i++] = IMAGE;
            }
            t[i++] = IMAGE_NEWLINE;
        }
        t[i] = IMAGE_END;
        return t;
    }

    /** The content key of an image: SHA-256 of its grid and patch values, as hex. */
    static String imageKey(DeepSeekImageProcessor.Patches p) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (int v : new int[]{p.nVitH(), p.nVitW(), p.nLlmH(), p.nLlmW()}) {
                md.update((byte) (v >>> 24));
                md.update((byte) (v >>> 16));
                md.update((byte) (v >>> 8));
                md.update((byte) v);
            }
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(1 << 16);
            float[] px = p.patches();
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

    /** Replaces every image position by a negative id of the image's content key and the position in its span. */
    static int[] mediaCacheKey(int[] ids, List<Image> images) {
        int[] out = ids.clone();
        for (Image im : images) {
            int seed = (int) Long.parseLong(imageKey(im.patches()).substring(0, 8), 16);
            for (int j = 0; j < im.length(); j++) {
                int h = seed ^ (j * 0x9E3779B1);
                h ^= h >>> 15;
                h *= 0x85EBCA6B;
                h ^= h >>> 13;
                out[im.start() + j] = ~(h & 0x7fffffff);
            }
        }
        return out;
    }
}
