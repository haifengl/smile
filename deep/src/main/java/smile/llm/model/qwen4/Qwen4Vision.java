/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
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
package smile.llm.model.qwen4;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import smile.llm.model.qwen.QwenVisionArgs;
import smile.llm.model.qwen.QwenVisionTower;
import smile.llm.model.qwen.QwenVlProcessor;
import static smile.llm.model.qwen4.Qx.*;

/**
 * The vision side of Qwen4: the 27-layer ViT of Qwen3-VL ({@link QwenVisionTower}, loaded from {@code model.visual.*}) and
 * the image preprocessing of {@link QwenVlProcessor}.
 */
final class Qwen4Vision implements AutoCloseable {
    private final QwenVisionArgs args;
    private final QwenVisionTower tower;
    private final QwenVlProcessor processor;
    private String dir;

    private Qwen4Vision(QwenVisionArgs args, QwenVisionTower tower, QwenVlProcessor processor) {
        this.args = args;
        this.tower = tower;
        this.processor = processor;
    }

    /**
     * Loads the tower when the checkpoint has one.
     *
     * @param dir       the checkpoint directory.
     * @param ck        the checkpoint.
     * @param tokenizer the tokenizer (the processor keeps it for chat rendering, which Qwen4 does elsewhere).
     * @return the vision side, or {@code null} for a text-only checkpoint.
     * @throws IOException if the files cannot be read.
     */
    static Qwen4Vision load(String dir, DeepSeekCheckpoint ck, smile.llm.model.qwen.Tokenizer tokenizer) throws IOException {
        QwenVisionArgs args = QwenVisionArgs.fromHuggingFace(Path.of(dir, "config.json").toString());
        if (args == null || !ck.has("model.visual.patch_embed.proj.weight")) {
            return null;
        }
        QwenVisionTower tower = new QwenVisionTower(args);
        Map<String, Tensor> state = new HashMap<>();
        List<String> names = new ArrayList<>(List.of("patch_embed.proj.weight", "patch_embed.proj.bias", "pos_embed.weight",
                "merger.linear_fc1.weight", "merger.linear_fc1.bias", "merger.linear_fc2.weight", "merger.linear_fc2.bias",
                "merger.norm.weight", "merger.norm.bias"));
        for (int i = 0; i < args.depth(); i++) {
            for (String n : new String[]{"attn.qkv", "attn.proj", "mlp.linear_fc1", "mlp.linear_fc2", "norm1", "norm2"}) {
                names.add("blocks." + i + "." + n + ".weight");
                names.add("blocks." + i + "." + n + ".bias");
            }
        }
        for (String n : names) {
            Tensor w = ck.get("model.visual." + n).to(device(), ScalarType.BFloat16);
            if (n.equals("patch_embed.proj.weight")) {
                // the Conv3d kernel [hidden, 3, 2, 16, 16] as the linear map over the flattened patch
                w = reshape(w, w.size(0), -1L);
            }
            state.put(n, w);
        }
        tower.to(device(), ScalarType.BFloat16);
        tower.loadStateDict(state, true);
        tower.eval();
        QwenVlProcessor processor = QwenVlProcessor.fromCheckpoint(dir, args, tokenizer);
        Qwen4Vision vision = new Qwen4Vision(args, tower, processor);
        vision.dir = dir;
        return vision;
    }

    QwenVisionArgs args() {
        return args;
    }

    /** One preprocessed image. */
    record Image(Tensor pixels, int[] grid, int tokens, String key, double[] times) {
        /** Whether this is a clip (one entry of {@code times} per group of frames). */
        boolean video() {
            return times != null;
        }
    }

    Image preprocess(String url) throws IOException {
        QwenVlProcessor.ImagePatches p = processor.image(url);
        return new Image(p.pixelValues(), p.gridThw(), args.mergedTokens(p.gridThw()[0], p.gridThw()[1], p.gridThw()[2]), url, null);
    }

    private int[] videoBounds;       // {shortest_edge, longest_edge} of video_preprocessor_config.json

    private int[] videoBounds() throws IOException {
        if (videoBounds == null) {
            videoBounds = new int[]{4096, 25165824};
            File f = new File(dir, "video_preprocessor_config.json");
            if (f.exists()) {
                var size = new tools.jackson.databind.ObjectMapper().readTree(f).get("size");
                if (size != null) {
                    videoBounds = new int[]{size.get("shortest_edge").asInt(), size.get("longest_edge").asInt()};
                }
            }
        }
        return videoBounds;
    }

    /**
     * Prepares a clip like the checkpoint's processor: {@code int(total / nativeFps * fps)} frames (at least 4, at most 768,
     * at most the clip) at {@code linspace(0, total - 1, n).round()}, resized together, with the midpoint time of every pair
     * of frames.
     *
     * @param url the video: a directory of frames, a GIF, or (with {@code ffmpeg} on the PATH) a video file.
     * @param fps the sampling rate (2 when {@code null}).
     * @return the clip.
     * @throws IOException if the clip cannot be read.
     */
    Image prepareVideo(String url, Double fps) throws IOException {
        double rate = fps == null ? 2.0 : fps;
        List<java.awt.image.BufferedImage> all = processor.loadVideoFrames(url, rate);
        int total = all.size();
        // frames of a directory or a GIF carry no native rate: every frame counts (a clip decoded by ffmpeg is already at `rate`)
        double nativeFps = rate;
        int n = Math.min(Math.min(Math.max((int) (total / nativeFps * rate), 4), 768), total);
        int[] indices = new int[n];
        List<java.awt.image.BufferedImage> frames = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            indices[i] = n == 1 ? 0 : (int) Math.rint(i * (total - 1.0) / (n - 1));
            frames.add(all.get(indices[i]));
        }
        int[] bounds = videoBounds();
        QwenVlProcessor.ImagePatches p = processor.video(frames, bounds[0], bounds[1]);
        int groups = p.gridThw()[0];
        double[] times = new double[groups];
        for (int g = 0; g < groups; g++) {
            int a = Math.min(2 * g, n - 1);
            int b = Math.min(2 * g + 1, n - 1);
            times[g] = (indices[a] / nativeFps + indices[b] / nativeFps) / 2;
        }
        return new Image(p.pixelValues(), p.gridThw(), args.mergedTokens(p.gridThw()[0], p.gridThw()[1], p.gridThw()[2]), url, times);
    }

    /**
     * Encodes an image.
     *
     * @param image the preprocessed image.
     * @return the features {@code [tokens, dim]} (bfloat16) that replace the image's placeholder tokens.
     */
    Tensor encode(Image image) {
        try (var guard = Tensor.noGradGuard()) {
            Tensor pixels = image.pixels().to(device(), ScalarType.BFloat16);
            return tower.forward(pixels, new int[][]{image.grid()});
        }
    }

    @Override
    public void close() {
        // the tower's weights live as long as the model
    }
}
