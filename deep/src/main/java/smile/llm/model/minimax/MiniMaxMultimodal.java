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
package smile.llm.model.minimax;

import smile.deep.tensor.Tensor;
import smile.llm.engine.MultimodalPrompt;

/**
 * A MiniMax-M3 prompt with its images and videos preprocessed: the token ids (every media placeholder expanded to
 * one id per vision token) plus the patch matrices and grids the vision tower encodes during prefill.
 *
 * @param inputIds    expanded prompt token ids.
 * @param imagePixels patches of all images back to back, {@code [N, patchDim]} float32 on the CPU, or {@code null}.
 * @param imageGrids  one {@code (t, h, w)} patch grid per image, in prompt order.
 * @param videoPixels patches of all videos back to back, or {@code null}.
 * @param videoGrids  one {@code (t, h, w)} patch grid per video, in prompt order.
 * @param cacheKey    the ids the prefix cache keys the prompt by: {@code inputIds} with every image and video placeholder
 *                    replaced by a negative id derived from the media's content and the position inside it, so two prompts
 *                    share a cached prefix only when their media are identical (the placeholder id is the same for every image).
 *
 * @author Haifeng Li
 */
public record MiniMaxMultimodal(int[] inputIds, Tensor imagePixels, int[][] imageGrids,
                                Tensor videoPixels, int[][] videoGrids, int[] cacheKey) implements MultimodalPrompt {
    /**
     * Creates a prompt keyed by its plain ids (no media-aware prefix reuse).
     *
     * @param inputIds    expanded prompt token ids.
     * @param imagePixels patches of all images back to back, {@code [N, patchDim]} float32 on the CPU, or {@code null}.
     * @param imageGrids  one {@code (t, h, w)} patch grid per image, in prompt order.
     * @param videoPixels patches of all videos back to back, or {@code null}.
     * @param videoGrids  one {@code (t, h, w)} patch grid per video, in prompt order.
     */
    public MiniMaxMultimodal(int[] inputIds, Tensor imagePixels, int[][] imageGrids, Tensor videoPixels, int[][] videoGrids) {
        this(inputIds, imagePixels, imageGrids, videoPixels, videoGrids, inputIds);
    }

    @Override
    public boolean hasVision() {
        return imagePixels != null || videoPixels != null;
    }

    /** Releases the CPU patch matrices. */
    public void close() {
        if (imagePixels != null) {
            imagePixels.close();
        }
        if (videoPixels != null) {
            videoPixels.close();
        }
    }

    /**
     * The prefix-cache key of an expanded prompt: every image and video placeholder becomes a negative id derived from its
     * media's content key and the position inside the media. Text ids are never negative, so keys of text and media cannot collide.
     *
     * @param ids        the expanded prompt ids.
     * @param imageId    the image placeholder id.
     * @param videoId    the video placeholder id.
     * @param imageSize  placeholders of each image, in prompt order.
     * @param imageKeys  one content key (hex, at least 8 characters) per image.
     * @param videoSize  placeholders of each video, in prompt order.
     * @param videoKeys  one content key per video.
     * @return the key, as long as {@code ids}.
     */
    static int[] mediaCacheKey(int[] ids, int imageId, int videoId, int[] imageSize, String[] imageKeys,
                               int[] videoSize, String[] videoKeys) {
        int[] out = ids.clone();
        int image = 0, imagePos = 0, video = 0, videoPos = 0;
        for (int i = 0; i < ids.length; i++) {
            int seed, j;
            if (ids[i] == imageId) {
                while (image < imageSize.length && imagePos >= imageSize[image]) {
                    image++;
                    imagePos = 0;
                }
                seed = image < imageKeys.length ? (int) Long.parseLong(imageKeys[image].substring(0, 8), 16) : 0;
                j = imagePos++;
            } else if (ids[i] == videoId) {
                while (video < videoSize.length && videoPos >= videoSize[video]) {
                    video++;
                    videoPos = 0;
                }
                seed = video < videoKeys.length ? ~(int) Long.parseLong(videoKeys[video].substring(0, 8), 16) : 0;
                j = videoPos++;
            } else {
                continue;
            }
            int h = seed ^ (j * 0x9E3779B1);
            h ^= h >>> 15;
            h *= 0x85EBCA6B;
            h ^= h >>> 13;
            out[i] = ~(h & 0x7fffffff);
        }
        return out;
    }

    /**
     * The content key of a medium: SHA-256 over its patch grid and patch values, as hex.
     *
     * @param pixels the patches, float32 on the CPU.
     * @param grid   the {@code (t, h, w)} patch grid.
     * @return the key.
     */
    static String mediaKey(Tensor pixels, int[] grid) {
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
