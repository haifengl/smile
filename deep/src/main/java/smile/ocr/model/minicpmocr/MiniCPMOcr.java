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
package smile.ocr.model.minicpmocr;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.ContentPart;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.parallel.ParallelConfig;
import smile.llm.model.qwen.InterleavedMRope;
import smile.llm.model.qwen.Qwen;
import smile.llm.model.qwen.QwenVlProcessor.ProcessedMultimodal;
import smile.llm.model.qwen.Tokenizer;
import smile.llm.model.qwen.VisionFrontEnd;
import smile.util.IntArrayList;

/**
 * MiniCPM-OCR 1.0: a Qwen3.5 text decoder, which {@link Qwen} runs, with its own
 * image processor and vision tower. The text of a page or region is recognized
 * from one image and a task prompt such as {@code Text Recognition:},
 * {@code Table Recognition:} or {@code Formula Recognition:}.
 * <p>
 * The images of a message are given as {@code data:} URLs, or as file paths or
 * HTTP URLs, so a server must check the URLs of its clients before they get here.
 *
 * @author Haifeng Li
 */
public class MiniCPMOcr implements VisionFrontEnd {
    private static final int IMAGE_TOKEN = 248056;
    private static final String PAD = "<|image_pad|>";
    /** The most images of a prompt. */
    private static final int MAX_IMAGES = 36;

    private final Tokenizer tokenizer;
    private final VisionTower tower;

    private MiniCPMOcr(Tokenizer tokenizer, VisionTower tower) {
        this.tokenizer = tokenizer;
        this.tower = tower;
    }

    /**
     * Loads the model on one device. The arguments are those of {@link Qwen#build}.
     *
     * @param checkpointDir the checkpoint directory.
     * @param maxBatchSize the most sequences in a batch.
     * @param maxSeqLen the most tokens of a sequence, 0 for the model's limit.
     * @param deviceId the CUDA device, or -1 for the CPU.
     * @param memFractionStatic the fraction of GPU memory for weights and caches.
     * @param kvCacheDtype the dtype of the KV cache, or {@code null}.
     * @param pageSize the tokens of a KV cache page.
     * @param modelLoaderThreads the threads that load weights, 0 for automatic.
     * @return the model.
     * @throws IOException if the checkpoint cannot be read.
     */
    public static Qwen build(String checkpointDir, int maxBatchSize, int maxSeqLen, byte deviceId,
                             double memFractionStatic, String kvCacheDtype, int pageSize,
                             int modelLoaderThreads) throws IOException {
        return Qwen.build(checkpointDir, maxBatchSize, maxSeqLen, deviceId, memFractionStatic, kvCacheDtype,
                pageSize, ParallelConfig.single(deviceId), modelLoaderThreads, 0, 0,
                (tokenizer, device, dtype, hidden) -> new MiniCPMOcr(tokenizer, new VisionTower(
                        Path.of(checkpointDir, "model.safetensors").toString(), hidden, device, dtype)));
    }

    @Override
    public ProcessedMultimodal process(Message[] dialog, ChatOptions options) throws IOException {
        List<ImageProcessor.Patches> images = new ArrayList<>();
        String prompt = render(dialog, options, images);
        int[] ids = expand(tokenizer.encodeWithSpecials(prompt), images);

        List<int[]> grids = new ArrayList<>();
        int length = 0;
        for (var image : images) {
            for (int[] size : image.sizes()) {
                grids.add(new int[] {1, size[0], size[1]});
            }
            length += image.pixels().length;
        }
        Tensor pixels = null;
        if (length > 0) {
            float[] flat = new float[length];
            int at = 0;
            for (var image : images) {
                System.arraycopy(image.pixels(), 0, flat, at, image.pixels().length);
                at += image.pixels().length;
            }
            int patch = 3 * ImageProcessor.PATCH * ImageProcessor.PATCH;
            pixels = Tensor.of(flat, length / patch, patch);
        }
        // Positions count tokens, also over images.
        int[] positions = new int[ids.length];
        for (int i = 0; i < positions.length; i++) {
            positions[i] = i;
        }
        return new ProcessedMultimodal(ids, new int[ids.length], pixels, grids.toArray(int[][]::new), new int[0][],
                new InterleavedMRope.MropePositions(positions, positions.clone(), positions.clone(), 0));
    }

    /** The chat template of the checkpoint, with one placeholder for each image. */
    private String render(Message[] dialog, ChatOptions options, List<ImageProcessor.Patches> images)
            throws IOException {
        if (dialog == null || dialog.length == 0) {
            throw new IllegalArgumentException("No messages");
        }
        if (options != null && options.hasTools()) {
            throw new IllegalArgumentException("MiniCPM-OCR does not call tools");
        }
        StringBuilder prompt = new StringBuilder();
        for (int i = 0; i < dialog.length; i++) {
            Message message = dialog[i];
            Role role = message.role();
            if (role != Role.system && role != Role.user && role != Role.assistant) {
                throw new IllegalArgumentException("Unsupported message role: " + role);
            }
            if (role == Role.system && i > 0) {
                throw new IllegalArgumentException("A system message must be the first message");
            }
            List<String> parts = new ArrayList<>();
            for (ContentPart part : message.parts()) {
                if (part instanceof TextPart text) {
                    // A placeholder in text would claim the tokens of an image.
                    if (text.text().contains(PAD) || text.text().contains("<|video_pad|>")) {
                        throw new IllegalArgumentException("Text must not contain media placeholder tokens");
                    }
                    parts.add(text.text());
                } else if (part instanceof ImageUrlPart image && role == Role.user) {
                    if (images.size() == MAX_IMAGES) {
                        throw new IllegalArgumentException("At most " + MAX_IMAGES + " images in a request");
                    }
                    images.add(ImageProcessor.process(ImageProcessor.decode(read(image.url()))));
                    parts.add(PAD);
                } else {
                    throw new IllegalArgumentException("Only images of user messages and text are supported");
                }
            }
            String content = String.join("\n", parts).strip();
            prompt.append("<|im_start|>").append(role.name()).append('\n');
            if (role == Role.assistant) {
                int end = content.lastIndexOf("</think>");
                if (end >= 0) {
                    content = content.substring(end + "</think>".length()).stripLeading();
                }
                prompt.append("<think>\n\n</think>\n\n");
            }
            prompt.append(content).append("<|im_end|>\n");
        }
        return prompt.append("<|im_start|>assistant\n<think>\n\n</think>\n\n").toString();
    }

    private static byte[] read(String url) throws IOException {
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma < 0 || !url.substring(0, comma).endsWith(";base64")) {
                throw new IOException("Invalid data URL: base64 is required");
            }
            try {
                return Base64.getDecoder().decode(url.substring(comma + 1));
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid base64 data", e);
            }
        }
        if (url.startsWith("http://") || url.startsWith("https://")) {
            try (var in = java.net.URI.create(url).toURL().openStream()) {
                return in.readAllBytes();
            }
        }
        return java.nio.file.Files.readAllBytes(url.startsWith("file:")
                ? Path.of(java.net.URI.create(url)) : Path.of(url));
    }

    /** Replaces the placeholder of each image by the tokens of its overview and tiles. */
    private int[] expand(int[] ids, List<ImageProcessor.Patches> images) {
        IntArrayList out = new IntArrayList();
        int next = 0;
        for (int id : ids) {
            if (id != IMAGE_TOKEN) {
                out.add(id);
                continue;
            }
            var image = images.get(next);
            out.add(tokenizer.encodeWithSpecials("<image_id>" + next + "</image_id><image>"));
            pads(out, image.tokens(0));
            out.add(tokenizer.encodeWithSpecials("</image>"));
            for (int row = 0, tile = 1; row < image.rows(); row++) {
                if (row > 0) {
                    out.add(tokenizer.encodeWithSpecials("\n"));
                }
                for (int column = 0; column < image.columns(); column++, tile++) {
                    out.add(tokenizer.encodeWithSpecials("<slice>"));
                    pads(out, image.tokens(tile));
                    out.add(tokenizer.encodeWithSpecials("</slice>"));
                }
            }
            next++;
        }
        return out.toArray();
    }

    private static void pads(IntArrayList out, int count) {
        for (int i = 0; i < count; i++) {
            out.add(IMAGE_TOKEN);
        }
    }

    @Override
    public Tensor encode(ProcessedMultimodal prompt) {
        int[][] grids = prompt.imageGridThw();
        int[][] sizes = new int[grids.length][];
        for (int i = 0; i < grids.length; i++) {
            sizes[i] = new int[] {grids[i][1], grids[i][2]};
        }
        return tower.forward(prompt.pixelValues(), sizes);
    }

    @Override
    public String family() {
        return "openbmb/minicpm-ocr";
    }

    @Override
    public int imageTokenId() {
        return IMAGE_TOKEN;
    }

    @Override
    public void close() {
        tower.close();
    }
}
