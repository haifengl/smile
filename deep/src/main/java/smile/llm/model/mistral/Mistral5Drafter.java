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

import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;

import static smile.llm.model.mistral.Mx.*;

/**
 * The multi-token predictor bundled with Mistral 5: one sparse-attention and MoE layer, applied once per draft. Its
 * entry at position p takes the token at p + 1 and the target's hidden state at p, and its output predicts the token at
 * p + 2 with the target's output layer. Its cache holds the entries written with the target's true states; the entries
 * of the second and later drafts are speculative and are dropped.
 *
 * @author Haifeng Li
 */
final class Mistral5Drafter {
    private final Tensor linear, norm, embeddingNorm, hiddenNorm, attentionNorm, ffnNorm;
    private final Mistral5Dsa dsa;
    private final Mistral5Moe moe;
    private final Mistral5ModelArgs args;

    Mistral5Drafter(DeepSeekCheckpoint ck, Mistral5ModelArgs args, Device device, Mistral5Parallel par) {
        this.args = args;
        String p = "mtp_layers.0";
        linear = weight(ck, "mtp_linear.weight", device);
        norm = weight(ck, "mtp_norm.weight", device);
        embeddingNorm = weight(ck, "mtp_norm_e.weight", device);
        hiddenNorm = weight(ck, "mtp_norm_h.weight", device);
        attentionNorm = weight(ck, p + ".attention_norm.weight", device);
        ffnNorm = weight(ck, p + ".ffn_norm.weight", device);
        dsa = new Mistral5Dsa(ck, p, args, device, par);
        moe = new Mistral5Moe(ck, p, args, device, par);
    }

    /** Grows a sequence's draft cache to hold {@code size} entries. */
    void reserve(Mistral5Dsa.State state, long size) {
        dsa.reserve(state, size);
    }

    /**
     * Appends entries to a sequence's draft cache and returns their outputs.
     *
     * @param embeddings {@code [T, dim]} bfloat16: the embeddings of the tokens after each position.
     * @param hidden     {@code [T, dim]} bfloat16: the hidden states of the positions.
     * @param state      the draft cache, extended.
     * @param at         {@code null}, or the positions of the entries, as for {@link Mistral5Dsa#forward}.
     * @return {@code [T, dim]} bfloat16.
     */
    Tensor forward(Tensor embeddings, Tensor hidden, Mistral5Dsa.State state, Tensor at) {
        double eps = args.normEps();
        Tensor joined = cat(-1, rms(embeddings, embeddingNorm, eps), rms(hidden, hiddenNorm, eps));
        Tensor x = linear(joined, linear);
        Tensor r = bf16(add(f32(x), f32(dsa.forward(rms(x, attentionNorm, eps), new Mistral5Dsa.State[]{state}, at))));
        Tensor z = rms(r, ffnNorm, eps);
        Tensor update = bf16(add(f32(moe.shared(z)), f32(moe.routed(z))));
        return rms(bf16(add(f32(r), f32(update))), norm, eps);
    }
}
