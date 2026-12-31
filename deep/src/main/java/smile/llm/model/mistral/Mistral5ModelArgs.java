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

import java.io.IOException;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Hyperparameters of the Mistral 5 family text model, read from the Mistral-native {@code params.json}.
 *
 * <p>The model is a stack of blocks, each one token mixer (linear attention, "GDP", or sparse attention, "DSA")
 * and at most one feed-forward (a dense clamped squared-ReLU network or a mixture of experts). The residual is
 * carried in several wide streams. {@code hybrid_layer_pattern} has one character per <em>sublayer</em>:
 * {@code M} linear attention, {@code *} sparse attention, {@code -} dense, {@code E} experts. See
 * {@code halo/docs/design/llm/MISTRAL5.md}.
 *
 * @author Haifeng Li
 */
public record Mistral5ModelArgs(
        int vocabSize, int dim, double normEps, int maxSeqLen, Block[] blocks,
        int streams, double maxForget,
        int gdpKeyHeads, int gdpValueHeads, int gdpKeyDim, int gdpValueDim, int gdpConvKernel,
        int gdpHouseholders, double gdpDecayLowerBound,
        int heads, int headDim,
        int indexHeads, int indexHeadDim, int indexTopk,
        int experts, int expertsPerToken, int sharedExperts, int expertDim, int latentDim, double routedScale,
        int denseDim, double activationClamp) {

    /**
     * The vision encoder of {@code params.json}.
     *
     * @param patchSize    the pixels of a patch side.
     * @param mergeSize    the patches of a token side.
     * @param maxImageSize the longest side of a resized image.
     * @param layers       the transformer layers.
     * @param heads        the attention heads.
     * @param ropeTheta    the base of the rotary frequencies.
     */
    public record Vision(int patchSize, int mergeSize, int maxImageSize, int layers, int heads, double ropeTheta) {
        /**
         * Reads the {@code vision_encoder} object.
         *
         * @param dir the checkpoint directory.
         * @return the parameters, or {@code null} for a text-only checkpoint.
         * @throws IOException if the file cannot be read.
         */
        public static Vision from(Path dir) throws IOException {
            JsonNode v = new ObjectMapper().readTree(dir.resolve("params.json").toFile()).get("vision_encoder");
            if (v == null || v.isNull()) {
                return null;
            }
            expect(v, "mm_projector_id", "patch_merge");
            return new Vision(need(v, "patch_size").asInt(), need(v, "spatial_merge_size").asInt(),
                    need(v, "max_image_size").asInt(), need(v, "num_hidden_layers").asInt(),
                    need(v, "num_attention_heads").asInt(), need(v, "rope_theta").asDouble());
        }
    }

    /** The token mixer of a block. */
    public enum Mixer { GDP, DSA }

    /** The feed-forward of a block. */
    public enum FeedForward { NONE, DENSE, MOE }

    /**
     * One block.
     *
     * @param mixerIndex the checkpoint's {@code layers.N} of the mixer (and of the experts).
     * @param mixer      the token mixer.
     * @param ffn        the feed-forward.
     */
    public record Block(int mixerIndex, Mixer mixer, FeedForward ffn) {
        /**
         * The checkpoint's {@code layers.N} holding the feed-forward, its norm and its residual connection: the
         * experts are stored with the mixer, a dense feed-forward under its own sublayer index.
         */
        public int ffnIndex() {
            return ffn == FeedForward.DENSE ? mixerIndex + 1 : mixerIndex;
        }
    }

    /** Parses a {@code hybrid_layer_pattern}. */
    static Block[] blocks(String pattern) {
        var blocks = new java.util.ArrayList<Block>();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == 'M' || c == '*') {
                blocks.add(new Block(i, c == 'M' ? Mixer.GDP : Mixer.DSA, FeedForward.NONE));
            } else {
                Block last = blocks.isEmpty() ? null : blocks.getLast();
                if ((c != '-' && c != 'E') || last == null || last.ffn() != FeedForward.NONE) {
                    throw new IllegalArgumentException("unexpected '" + c + "' at " + i + " of " + pattern);
                }
                blocks.set(blocks.size() - 1, new Block(last.mixerIndex(), last.mixer(),
                        c == '-' ? FeedForward.DENSE : FeedForward.MOE));
            }
        }
        return blocks.toArray(Block[]::new);
    }

    /**
     * Reads {@code params.json}.
     *
     * @param dir the checkpoint directory.
     * @return the model arguments.
     * @throws IOException if the file cannot be read.
     */
    public static Mistral5ModelArgs from(Path dir) throws IOException {
        JsonNode p = new ObjectMapper().readTree(dir.resolve("params.json").toFile());
        JsonNode gdp = need(p, "gdp"), dsa = need(p, "dsa"), moe = need(p, "moe");
        JsonNode residual = need(need(p, "residual"), "wide_residual");
        String pattern = need(p, "hybrid_layer_pattern").asString();
        if (pattern.length() != need(p, "n_layers").asInt()) {
            throw new IllegalArgumentException("hybrid_layer_pattern does not have n_layers sublayers");
        }
        // only what this model uses is supported; refuse a checkpoint that would silently run differently
        expect(p, "ffn_type", "squared_relu");
        expect(p, "nope", "nope");
        expect(moe, "renorm_strategy", "NORMALIZED_SIGMOID");
        expect(moe, "router_bias_space", "logit");
        expect(gdp, "output_gate", "mamba2");
        return new Mistral5ModelArgs(
                need(p, "vocab_size").asInt(), need(p, "dim").asInt(), need(p, "norm_eps").asDouble(),
                need(p, "max_position_embeddings").asInt(), blocks(pattern),
                need(residual, "num_residuals").asInt(), need(need(residual, "retention"), "max_forget").asDouble(),
                need(gdp, "n_qk_heads").asInt(), need(gdp, "n_v_heads").asInt(),
                need(gdp, "qk_head_dim").asInt(), need(gdp, "v_head_dim").asInt(),
                need(gdp, "conv_kernel_size").asInt(), need(gdp, "num_householder").asInt(),
                need(need(gdp, "decay"), "lower_bound").asDouble(),
                need(p, "n_heads").asInt(), need(p, "head_dim").asInt(),
                need(dsa, "n_heads").asInt(), need(dsa, "head_dim").asInt(), need(dsa, "topk").asInt(),
                need(moe, "num_experts").asInt(), need(moe, "num_experts_per_tok").asInt(),
                need(moe, "num_shared_experts").asInt(), need(moe, "expert_hidden_dim").asInt(),
                need(moe, "expert_latent_dim").asInt(), need(moe, "routed_scale").asDouble(),
                need(p, "hidden_dim").asInt(), need(p, "squared_relu_tanh_clamp_scale").asDouble());
    }

    private static JsonNode need(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("params.json lacks " + field);
        }
        return value;
    }

    private static void expect(JsonNode node, String field, String value) {
        if (!value.equals(need(node, field).asString())) {
            throw new IllegalArgumentException("unsupported " + field + ": " + node.get(field).asString());
        }
    }
}
