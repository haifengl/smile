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

import java.io.File;
import java.io.IOException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code vision_config} of a DeepSeek-V4.1 checkpoint.
 *
 * @param layers          ViT blocks.
 * @param dim             ViT width.
 * @param heads           ViT attention heads.
 * @param ropeTheta       base of the ViT's rotary frequencies.
 * @param patchSize       pixels per patch side.
 * @param downsample      the aligner's folding ratio: patches per LLM token side.
 * @param maxImageTokens  most LLM positions one image may take (including its delimiters and row ends).
 * @param minPixels       smaller images are scaled up to this many pixels.
 * @param maxWhRatio      widest aspect ratio kept, or 0 for no limit.
 * @param imageTokenId    the id every position of an image span carries in the prompt.
 *
 * @author Haifeng Li
 */
public record DeepSeekVisionArgs(int layers, int dim, int heads, double ropeTheta, int patchSize, int downsample,
                                 int maxImageTokens, int minPixels, double maxWhRatio, int imageTokenId) {
    /**
     * Reads the vision settings of a checkpoint's {@code config.json}.
     *
     * @param configJson the file.
     * @return the settings, or {@code null} if the checkpoint has no vision tower.
     * @throws IOException if the file cannot be read.
     */
    public static DeepSeekVisionArgs load(File configJson) throws IOException {
        JsonNode root = new ObjectMapper().readTree(configJson);
        JsonNode v = root.get("vision_config");
        if (v == null || v.path("num_hidden_layers").asInt(0) <= 0) {
            return null;
        }
        JsonNode r = v.path("max_wh_ratio");
        return new DeepSeekVisionArgs(v.get("num_hidden_layers").asInt(), v.get("hidden_size").asInt(),
                v.get("num_attention_heads").asInt(), v.path("rope_theta").asDouble(10000.0),
                v.get("patch_size").asInt(), v.get("downsample_ratio").asInt(), v.get("max_image_tokens").asInt(),
                v.path("min_pixels").asInt(544 * 544), r.isNumber() ? r.asDouble() : 0.0,
                root.path("image_token_id").asInt(129264));
    }
}
