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

import smile.deep.tensor.Tensor;
import smile.llm.model.deepseek.DeepSeekCheckpoint;
import static smile.llm.model.qwen4.Qx.*;

/**
 * The multi-token predictor of Qwen4: one sparse attention + MoE layer with its own hyper-connections and caches. At a
 * position {@code i} it combines the pre-final-mixer stream {@code [4 * dim]} of the main model at {@code i} with the
 * embedding of the token {@code i + 1} and predicts the token {@code i + 2}. The stream the layer ends with (before its own
 * final mixer) feeds the next draft step.
 *
 * @author Haifeng Li
 */
final class Qwen4Mtp {
    private final Qwen4ModelArgs args;
    private final Tensor embed;
    private final Tensor head;
    private final Tensor normEmbedding;       // 1 + w [dim]
    private final Tensor normHidden;          // 1 + w [4 * dim]
    private final Tensor fcEmbedding;         // [dim, dim]
    private final Tensor fcHidden;            // [dim, dim] shared by the 4 branches
    private final Qwen4Hc attnHc;
    private final Qwen4Hc mlpHc;
    private final Qwen4Hc mixer;
    private final Qwen4Attention attention;
    private final Qwen4Moe moe;

    Qwen4Mtp(DeepSeekCheckpoint ck, Qwen4ModelArgs args, Tensor embed, Tensor head) {
        this.args = args;
        this.embed = embed;
        this.head = head;
        this.normEmbedding = gemmaWeight(ck, "mtp.pre_fc_norm_embedding.weight");
        this.normHidden = gemmaWeight(ck, "mtp.pre_fc_norm_hidden.weight");
        this.fcEmbedding = load(ck, "mtp.fc_embedding.weight");
        this.fcHidden = load(ck, "mtp.fc_hidden.weight");
        String p = "mtp.layers.0.";
        this.attnHc = new Qwen4Hc(ck, p + "attn_hyper_connection.", args, true);
        this.mlpHc = new Qwen4Hc(ck, p + "mlp_hyper_connection.", args, true);
        this.mixer = new Qwen4Hc(ck, "mtp.hyper_connection_mixer.", args, false);
        this.attention = new Qwen4Attention(ck, p, args);
        this.moe = new Qwen4Moe(ck, p + "mlp.", args);
    }

    /**
     * Whether the checkpoint has the predictor.
     *
     * @param ck the checkpoint.
     * @return {@code true} when {@code mtp.fc_embedding.weight} exists.
     */
    static boolean available(DeepSeekCheckpoint ck) {
        return ck.has("mtp.fc_embedding.weight");
    }

    /** A request's cache of the predictor layer. */
    Qwen4Attention.State newState(int capacity) {
        return attention.newState(capacity);
    }

    void grow(Qwen4Attention.State st, int capacity) {
        attention.grow(st, capacity);
    }

    /**
     * The predictor on a chunk of rows.
     *
     * @param tokens the tokens {@code i + 1} of the rows.
     * @param stream the main model streams (or the previous draft streams) of the rows {@code [T, 4 * dim]}.
     * @param st     the request's cache (updated).
     * @param p0     the position of the first row.
     * @return {@code {logits [T, vocab] float32, stream [T, 4 * dim]}}.
     */
    Tensor[] forward(int[] tokens, Tensor stream, Qwen4Attention.State st, int p0) {
        return forward(tokens, stream, st, p0, true);
    }

    /** As {@link #forward(int[], Tensor, Qwen4Attention.State, int)}; without {@code logits} the output head is skipped ({@code [0]} is {@code null}). */
    Tensor[] forward(int[] tokens, Tensor stream, Qwen4Attention.State st, int p0, boolean logits) {
        long t = tokens.length;
        int dim = args.dim();
        int hc = args.hcCount();
        long[] idl = new long[tokens.length];
        for (int i = 0; i < idl.length; i++) {
            idl[i] = tokens[i];
        }
        Tensor emb = o("aten::embedding", embed, Tensor.of(idl).to(device()));                      // [T, dim]
        Tensor e = gemmaRms(emb, normEmbedding, args.normEps(), dim);
        Tensor h = gemmaRms(stream, normHidden, args.normEps(), (long) hc * dim);
        Tensor ep = linear(e, fcEmbedding);                                                         // [T, dim]
        Tensor hp = reshape(linear(reshape(h, t * hc, dim), fcHidden), t, hc, dim);
        Tensor x = reshape(add(hp, unsqueeze(ep, 1)), t, (long) hc * dim);
        Qwen4Hc.Mixed m = attnHc.mix(x);
        Tensor a = attention.forward(m.block(), st, p0, null);
        x = attnHc.combine(x, a, m.normed());
        Qwen4Hc.Mixed m2 = mlpHc.mix(x);
        x = mlpHc.combine(x, moe.forward(m2.block()), m2.normed());
        if (!logits) {
            return new Tensor[]{null, x};
        }
        Tensor fin = mixer.mix(x).block();
        return new Tensor[]{f32(linear(fin, head)), x};
    }

    /**
     * The predictor on {@code R} rows on fixed buffers (a CUDA graph can capture it): the attention runs row by row, so a row
     * sees the cache entries of the rows before it.
     *
     * @param ids    the tokens {@code i + 1} of the rows, int64 {@code [R]}.
     * @param stream the streams {@code [R, 4 * dim]}.
     * @param st     the request's cache.
     * @param posF   float32 {@code [R]}: the cache positions of the rows.
     * @param posL   int64 {@code [R]}.
     * @param ropeF  float32 {@code [R]}: the rotary positions.
     * @param logits whether to compute the draft tokens.
     * @return {@code {argmax tokens [R] int64 or null, stream [R, 4 * dim]}}.
     */
    Tensor[] rows(Tensor ids, Tensor stream, Qwen4Attention.State st, Tensor posF, Tensor posL, Tensor ropeF, boolean logits) {
        int r = (int) ids.size(0);
        int dim = args.dim();
        int hc = args.hcCount();
        Tensor emb = o("aten::embedding", embed, ids);
        Tensor e = gemmaRms(emb, normEmbedding, args.normEps(), dim);
        Tensor h = gemmaRms(stream, normHidden, args.normEps(), (long) hc * dim);
        Tensor ep = linear(e, fcEmbedding);
        Tensor hp = reshape(linear(reshape(h, (long) r * hc, dim), fcHidden), r, hc, dim);
        Tensor x = reshape(add(hp, unsqueeze(ep, 1)), r, (long) hc * dim);
        Qwen4Hc.Mixed m = attnHc.mix(x);
        Tensor[] parts = new Tensor[r];
        for (int i = 0; i < r; i++) {
            parts[i] = attention.decode(narrow(m.block(), 0, i, 1), st, narrow(posF, 0, i, 1), narrow(posL, 0, i, 1), narrow(ropeF, 0, i, 1));
        }
        Tensor a = r == 1 ? parts[0] : cat(0, parts);
        x = attnHc.combine(x, a, m.normed());
        Qwen4Hc.Mixed m2 = mlpHc.mix(x);
        x = mlpHc.combine(x, moe.forward(m2.block()), m2.normed());
        if (!logits) {
            return new Tensor[]{null, x};
        }
        Tensor fin = mixer.mix(x).block();
        Tensor lg = f32(linear(fin, head));
        return new Tensor[]{o("aten::argmax", lg, -1L, false), x};
    }

    /** Makes the decode constants of the attention (before a CUDA graph capture). */
    void prepare(Qwen4Attention.State st) {
        attention.ensureConstants(st);
    }
}
