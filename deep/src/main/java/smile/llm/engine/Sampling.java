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
package smile.llm.engine;

import smile.deep.tensor.Tensor;
import smile.torch.Aten;

/**
 * Shared sampling helpers for greedy / temperature + nucleus decoding.
 *
 * @author Haifeng Li
 */
public final class Sampling {
    private Sampling() {}

    /**
     * Greedy argmax on device; synchronizes a single scalar to the host via
     * {@link Tensor#getLong(long...)} (works on views; avoids a full-vocab D2H).
     *
     * @param logits last-step logits {@code [batch, vocab]} (or {@code [1, vocab]}).
     * @return sampled token id for batch row 0.
     */
    public static int sampleGreedyTokenId(Tensor logits) {
        try (Tensor arg = logits.argmax(-1, false)) {
            if (arg.dim() == 0) {
                return (int) arg.getLong();
            }
            return (int) arg.getLong(0);
        }
    }

    /**
     * Batched greedy argmax; one kernel and one host copy for the whole batch.
     *
     * @param logits last-step logits {@code [batch, vocab]}.
     * @return token id per batch row.
     */
    public static int[] sampleGreedyTokenIds(Tensor logits) {
        try (Tensor arg = logits.argmax(-1, false);
             Tensor cpu = arg.to(smile.deep.tensor.Device.CPU())) {
            return toIntIds(cpu.longArray());
        }
    }

    /**
     * Batched sample: greedy when {@code temperature <= 0}, otherwise one
     * temperature + nucleus draw for every row of {@code [batch, vocab]}.
     *
     * @param logits      logits {@code [batch, vocab]}.
     * @param temperature sampling temperature ({@code <= 0} → greedy).
     * @param topp        nucleus sampling threshold.
     * @return sampled token ids {@code [batch]}.
     */
    public static int[] sampleTokenIds(Tensor logits, double temperature, double topp) {
        if (temperature <= 0) {
            return sampleGreedyTokenIds(logits);
        }
        try (Tensor next = sampleNext(logits, temperature, topp);
             Tensor cpu = next.to(smile.deep.tensor.Device.CPU())) {
            return toIntIds(cpu.longArray());
        }
    }

    /**
     * The min-p filter: drops the tokens whose probability at {@code temperature} is below {@code minp} times that of
     * the most likely one. In logits this is a distance of {@code temperature * ln(minp)} from the largest.
     *
     * @param logits      logits {@code [..., vocab]}; not closed by this method.
     * @param temperature the sampling temperature that will be applied, positive.
     * @param minp        the threshold in {@code (0, 1]}.
     * @return the logits with the dropped tokens at negative infinity; the caller owns the tensor.
     */
    public static Tensor minP(Tensor logits, double temperature, double minp) {
        try (Tensor max = Aten.one("aten::amax", logits, new long[]{-1}, true);
             Tensor threshold = max.add(temperature * Math.log(minp));
             Tensor dropped = Aten.one("aten::lt.Tensor", logits, threshold)) {
            return Aten.one("aten::masked_fill.Scalar", logits, dropped, Double.NEGATIVE_INFINITY);
        }
    }

    /**
     * {@link #sampleTokenIds(Tensor, double, double)} with the min-p filter.
     *
     * @param logits      logits {@code [batch, vocab]}.
     * @param temperature sampling temperature ({@code <= 0} is greedy, which the filter cannot change).
     * @param topp        nucleus sampling threshold.
     * @param minp        min-p threshold; {@code <= 0} is off.
     * @return sampled token ids {@code [batch]}.
     */
    public static int[] sampleTokenIds(Tensor logits, double temperature, double topp, double minp) {
        if (temperature <= 0 || minp <= 0) {
            return sampleTokenIds(logits, temperature, topp);
        }
        try (Tensor kept = minP(logits, temperature, minp)) {
            return sampleTokenIds(kept, temperature, topp);
        }
    }

    private static int[] toIntIds(long[] ids) {
        int[] out = new int[ids.length];
        for (int i = 0; i < ids.length; i++) {
            out[i] = (int) ids[i];
        }
        return out;
    }

    /**
     * Samples the next token from last-position logits {@code [batch, vocab]}
     * (or {@code [batch, 1, vocab]} squeezed by the caller).
     *
     * @param logits      last-step logits; not closed by this method.
     * @param temperature {@code <= 0} selects greedy {@code argmax}.
     * @param topp        nucleus threshold when {@code temperature > 0}.
     * @return owned token ids shaped {@code [batch]} (caller must close).
     */
    public static Tensor sampleNext(Tensor logits, double temperature, double topp) {
        if (temperature > 0) {
            try (var scaled = logits.div(temperature);
                 var probs = scaled.softmax(-1);
                 Tensor sampled = probs.topp(topp)) {
                return sampled.reshape(-1);
            }
        }
        try (Tensor arg = logits.argmax(-1, false)) {
            return arg.reshape(-1);
        }
    }

    /**
     * Merges sampled tokens with prompt-overlay positions using the input mask.
     *
     * @param textMask      {@code true} where the sequence still holds prompt tokens.
     * @param currentTokens tokens currently at this position (prompt or pad).
     * @param nextToken     freshly sampled tokens.
     * @return owned merged tokens (caller must close).
     */
    public static Tensor mergeWithPromptMask(Tensor textMask, Tensor currentTokens, Tensor nextToken) {
        return Tensor.where(textMask, currentTokens, nextToken);
    }
}
