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

import java.awt.image.BufferedImage;

/**
 * The DeepSeek-V4.1 image processor, a port of the checkpoint's {@code inference/image_processor.py}: the image is
 * sized to a whole number of 14-pixel patches (scaled up to the minimum pixel count, down to the token budget), resized
 * and padded with gray in the way PIL's {@code ImageOps.pad} does (bicubic, centred), normalised to [-1, 1] and cut
 * into patches. The bicubic resize reproduces Pillow's fixed-point 8-bit resampler, so the patches match the reference.
 *
 * @author Haifeng Li
 */
public final class DeepSeekImageProcessor {
    /**
     * One preprocessed image.
     *
     * @param patches float32 values already rounded to bf16 {@code [nVitH * nVitW, 3, p, p]}, flattened.
     * @param nVitH   patch rows.
     * @param nVitW   patch columns.
     * @param nLlmH   LLM token rows after the aligner.
     * @param nLlmW   LLM token columns after the aligner.
     */
    public record Patches(float[] patches, int nVitH, int nVitW, int nLlmH, int nLlmW) {
        /**
         * Returns the number of positions the image takes in the prompt: start, rows of tokens with a row end, and end.
         *
         * @return number of prompt token positions occupied by the image.
         */
        public int tokens() {
            return numImageTokens(nLlmH, nLlmW);
        }
    }

    private final DeepSeekVisionArgs args;

    /**
     * Constructor.
     *
     * @param args the vision settings.
     */
    public DeepSeekImageProcessor(DeepSeekVisionArgs args) {
        this.args = args;
    }

    /**
     * Positions an image takes in the prompt.
     *
     * @param nLlmH token rows.
     * @param nLlmW token columns.
     * @return {@code nLlmH * (nLlmW + 1) + 2}.
     */
    public static int numImageTokens(int nLlmH, int nLlmW) {
        return nLlmH * (nLlmW + 1) + 2;
    }

    /** The token grid the aligner produces from a pixel size. */
    private int[] llmGrid(int h, int w) {
        int p = args.patchSize(), r = args.downsample();
        return new int[]{(int) Math.ceil(Math.floorDiv(h, p) / (double) r), (int) Math.ceil(Math.floorDiv(w, p) / (double) r)};
    }

    /** Largest aspect-preserving pixel size whose token grid fits the budget. */
    private int[] solveResizeRatio(int height, int width, int maxTokens) {
        int p = args.patchSize(), cell = p * args.downsample();
        double r = (double) height / width;
        double maxW = Math.sqrt((maxTokens - 2) / r + 0.25) - 0.5;
        double maxH = maxW * r;
        if (maxW < 1.0) {
            return new int[]{(maxTokens - 2) / 2 * cell, cell};
        }
        if (maxH < 1.0) {
            return new int[]{cell, (maxTokens - 3) * cell};
        }
        double beta = Math.min(Math.floor(maxW) * cell / width, Math.floor(maxH) * cell / height);
        return new int[]{(int) Math.floor(height * beta / p) * p, (int) Math.floor(width * beta / p) * p};
    }

    /**
     * Plans the pixel size of an image.
     *
     * @param width  original width.
     * @param height original height.
     * @return {@code {nLlmH, nLlmW, bestHeight, bestWidth}}.
     */
    public int[] plan(int width, int height) {
        int p = args.patchSize();
        if (args.maxWhRatio() > 0 && width > height * args.maxWhRatio()) {
            width = (int) (height * args.maxWhRatio());
        }
        if (width > 0 && height > 0 && (long) width * height < args.minPixels()) {
            double ratio = Math.sqrt((double) args.minPixels() / ((double) width * height));
            width = (int) (width * ratio);
            height = (int) (height * ratio);
        }
        int bestW = (int) Math.ceil(width / (double) p) * p;
        int bestH = (int) Math.ceil(height / (double) p) * p;
        int[] g = llmGrid(bestH, bestW);
        if (numImageTokens(g[0], g[1]) > args.maxImageTokens()) {
            int[] b = solveResizeRatio(height, width, args.maxImageTokens());
            bestH = b[0];
            bestW = b[1];
            g = llmGrid(bestH, bestW);
            if (numImageTokens(g[0], g[1]) > args.maxImageTokens()) {
                throw new IllegalArgumentException("image does not fit the token budget");
            }
        }
        return new int[]{g[0], g[1], bestH, bestW};
    }

    /** Rounds to the nearest bfloat16 (ties to even), as the reference's {@code .to(torch.bfloat16)} does. */
    static float bf16(float v) {
        int bits = Float.floatToRawIntBits(v);
        bits += 0x7fff + ((bits >> 16) & 1);
        return Float.intBitsToFloat(bits & 0xffff0000);
    }

    /**
     * Preprocesses one image.
     *
     * @param image the decoded image (alpha is dropped, as PIL's {@code convert("RGB")} does).
     * @return the patches and grids.
     */
    public Patches process(BufferedImage image) {
        int p = args.patchSize();
        int w0 = image.getWidth(), h0 = image.getHeight();
        if (w0 < 1 || h0 < 1) {
            throw new IllegalArgumentException("empty image");
        }
        int[] plan = plan(w0, h0);
        int bestH = plan[2], bestW = plan[3];
        byte[] src = new byte[w0 * h0 * 3];
        for (int y = 0; y < h0; y++) {
            for (int x = 0; x < w0; x++) {
                int rgb = image.getRGB(x, y);
                int o = (y * w0 + x) * 3;
                src[o] = (byte) (rgb >> 16);
                src[o + 1] = (byte) (rgb >> 8);
                src[o + 2] = (byte) rgb;
            }
        }
        // ImageOps.pad(image, (bestW, bestH), color=gray) of current Pillow: fit inside, keep the aspect (sizes and
        // offsets use Python's round, half to even), centre
        int rw = bestW, rh = bestH;
        double imRatio = (double) w0 / h0, destRatio = (double) bestW / bestH;
        if (imRatio != destRatio) {
            if (imRatio > destRatio) {
                rh = (int) Math.rint((double) h0 / w0 * bestW);
            } else {
                rw = (int) Math.rint((double) w0 / h0 * bestH);
            }
        }
        byte[] resized = rw == w0 && rh == h0 ? src : PilResample.bicubic(src, w0, h0, rw, rh);
        byte[] canvas = new byte[bestW * bestH * 3];
        java.util.Arrays.fill(canvas, (byte) 127);
        int ox = (int) Math.rint((bestW - rw) * 0.5), oy = (int) Math.rint((bestH - rh) * 0.5);
        for (int y = 0; y < rh; y++) {
            System.arraycopy(resized, y * rw * 3, canvas, ((y + oy) * bestW + ox) * 3, rw * 3);
        }
        int nh = bestH / p, nw = bestW / p;
        float[] out = new float[nh * nw * 3 * p * p];
        for (int py = 0; py < nh; py++) {
            for (int px = 0; px < nw; px++) {
                int base = ((py * nw + px) * 3) * p * p;
                for (int c = 0; c < 3; c++) {
                    for (int y = 0; y < p; y++) {
                        for (int x = 0; x < p; x++) {
                            int v = canvas[((py * p + y) * bestW + px * p + x) * 3 + c] & 255;
                            out[base + (c * p + y) * p + x] = bf16(((v / 255f) - 0.5f) / 0.5f);
                        }
                    }
                }
            }
        }
        return new Patches(out, nh, nw, plan[0], plan[1]);
    }
}
