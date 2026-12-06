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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Hyperparameters of Qwen4-35B-A3B from the checkpoint's {@code config.json} (see {@code QWEN4.md}).
 *
 * @param vocabSize          vocabulary size.
 * @param dim                hidden size.
 * @param numLayers          decoder layers.
 * @param normEps            RMS norm epsilon.
 * @param fullAttention      per layer, whether it is a (sparse) full attention layer, else Gated DeltaNet.
 * @param numHeads           query heads of the full attention.
 * @param numKvHeads         key/value heads of the full attention.
 * @param headDim            head dimension of the full attention.
 * @param ropeDim            rotary dimensions of the full attention ({@code partial_rotary_factor * head_dim}).
 * @param ropeTheta          rotary base.
 * @param linearKeyHeads     DeltaNet key heads.
 * @param linearValueHeads   DeltaNet value heads.
 * @param linearKeyDim       DeltaNet key head dimension.
 * @param linearValueDim     DeltaNet value head dimension.
 * @param convKernel         DeltaNet convolution kernel.
 * @param indexHeads         indexer query heads.
 * @param indexHeadDim       indexer head dimension.
 * @param indexBudget        selected tokens per query (multiple of the compression ratio).
 * @param indexRatio         tokens per compressed indexer key.
 * @param numExperts         routed experts.
 * @param topk               experts per token.
 * @param moeInter           routed expert intermediate size.
 * @param sharedInter        shared expert intermediate size (0 = none).
 * @param hcCount            hyper-connection branches.
 * @param hcLowrank          hyper-connection gate rank.
 * @param ngramSize          n-gram order of the PLE (hashes of 2 .. ngramSize tokens).
 * @param headsPerNgram      hash heads per n-gram order.
 * @param ngramVocabBase     minimum rows per hash head (the heads use the next primes).
 * @param ngramDivisor       the table rows are padded to a multiple of this.
 * @param pleDim             PLE embedding width (heads x row width).
 * @param pleLayer           index of the layer that carries the PLE (0-based).
 * @param pleConvKernel      PLE convolution kernel.
 * @param mtpLayers          MTP layers.
 * @param eosTokenId         end-of-text token (also the n-gram boundary token).
 * @param maxSeqLen          maximum positions.
 * @param imageTokenId       image placeholder token.
 * @param videoTokenId       video placeholder token.
 */
public record Qwen4ModelArgs(
        int vocabSize,
        int dim,
        int numLayers,
        double normEps,
        boolean[] fullAttention,
        int numHeads,
        int numKvHeads,
        int headDim,
        int ropeDim,
        double ropeTheta,
        int linearKeyHeads,
        int linearValueHeads,
        int linearKeyDim,
        int linearValueDim,
        int convKernel,
        int indexHeads,
        int indexHeadDim,
        int indexBudget,
        int indexRatio,
        int numExperts,
        int topk,
        int moeInter,
        int sharedInter,
        int hcCount,
        int hcLowrank,
        int ngramSize,
        int headsPerNgram,
        long ngramVocabBase,
        int ngramDivisor,
        int pleDim,
        int pleLayer,
        int pleConvKernel,
        int mtpLayers,
        int eosTokenId,
        int maxSeqLen,
        int imageTokenId,
        int videoTokenId) {

    /**
     * The checkpoint tensor prefix of a layer.
     *
     * @param layer the layer.
     * @return the prefix.
     */
    public String layerPrefix(int layer) {
        return "model.language_model.layers." + layer + ".";
    }

    /**
     * Number of full attention layers.
     *
     * @return the count.
     */
    public int numFullAttention() {
        int n = 0;
        for (boolean b : fullAttention) {
            n += b ? 1 : 0;
        }
        return n;
    }

    /**
     * Reads {@code config.json}.
     *
     * @param configJson the file.
     * @return the arguments.
     * @throws IOException if the file cannot be read.
     */
    public static Qwen4ModelArgs load(File configJson) throws IOException {
        JsonNode root = new ObjectMapper().readTree(configJson);
        JsonNode t = root.has("text_config") ? root.get("text_config") : root;
        int layers = t.get("num_hidden_layers").asInt();
        boolean[] full = new boolean[layers];
        JsonNode types = t.get("layer_types");
        for (int i = 0; i < layers; i++) {
            full[i] = types != null ? "full_attention".equals(types.get(i).asString()) : (i % 4 == 3);
        }
        JsonNode rope = t.path("rope_parameters");
        double partial = rope.has("partial_rotary_factor") ? rope.get("partial_rotary_factor").asDouble()
                : t.path("partial_rotary_factor").asDouble(1.0);
        int headDim = t.get("head_dim").asInt();
        int pleLayer = t.get("ple_layer_ids").get(0).asInt() - 1;
        return new Qwen4ModelArgs(
                t.get("vocab_size").asInt(),
                t.get("hidden_size").asInt(),
                layers,
                t.path("rms_norm_eps").asDouble(1e-6),
                full,
                t.get("num_attention_heads").asInt(),
                t.get("num_key_value_heads").asInt(),
                headDim,
                (int) Math.round(headDim * partial),
                rope.has("rope_theta") ? rope.get("rope_theta").asDouble() : t.get("rope_theta").asDouble(),
                t.get("linear_num_key_heads").asInt(),
                t.get("linear_num_value_heads").asInt(),
                t.get("linear_key_head_dim").asInt(),
                t.get("linear_value_head_dim").asInt(),
                t.get("linear_conv_kernel_dim").asInt(),
                t.get("indexer_n_heads").asInt(),
                t.get("indexer_head_dim").asInt(),
                t.get("indexer_budget").asInt(),
                t.get("indexer_compress_ratio").asInt(),
                t.get("num_experts").asInt(),
                t.get("num_experts_per_tok").asInt(),
                t.get("moe_intermediate_size").asInt(),
                t.path("shared_expert_intermediate_size").asInt(0),
                t.get("hc_count").asInt(),
                t.get("hc_lowrank").asInt(),
                t.get("ngram_size").asInt(),
                t.get("heads_per_ngram").asInt(),
                t.get("ngram_vocab_size_base").asLong(),
                t.get("make_ngram_vocab_size_divisible_by").asInt(),
                t.get("ple_embed_dim").asInt(),
                pleLayer,
                t.get("ple_conv_kernel_size").asInt(),
                t.path("mtp_num_hidden_layers").asInt(0),
                t.get("eos_token_id").asInt(),
                t.get("max_position_embeddings").asInt(),
                root.path("image_token_id").asInt(-1),
                root.path("video_token_id").asInt(-1));
    }

    /**
     * A copy with the first {@code n} layers only (test slices).
     *
     * @param n layers to keep.
     * @return the slice.
     */
    public Qwen4ModelArgs slice(int n) {
        boolean[] full = java.util.Arrays.copyOf(fullAttention, n);
        return new Qwen4ModelArgs(vocabSize, dim, n, normEps, full, numHeads, numKvHeads, headDim, ropeDim, ropeTheta,
                linearKeyHeads, linearValueHeads, linearKeyDim, linearValueDim, convKernel, indexHeads, indexHeadDim,
                indexBudget, indexRatio, numExperts, topk, moeInter, sharedInter, hcCount, hcLowrank, ngramSize,
                headsPerNgram, ngramVocabBase, ngramDivisor, pleDim, pleLayer, pleConvKernel, mtpLayers, eosTokenId,
                maxSeqLen, imageTokenId, videoTokenId);
    }
}
