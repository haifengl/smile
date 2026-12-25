/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.whisper;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import static org.junit.jupiter.api.Assertions.*;

public class WhisperDecoderTest {
    private static final WhisperDecoder.Config TINY = new WhisperDecoder.Config(20, 6, 8, 2, 16, 2);

    /** A tiny model in float32, whatever default type other tests left behind. */
    private static WhisperDecoder tiny() {
        WhisperDecoder decoder = new WhisperDecoder(TINY);
        decoder.to(Device.CPU(), ScalarType.Float);
        return decoder;
    }

    /** Deterministic values for every weight, by name. */
    private static Map<String, Tensor> weights(WhisperDecoder decoder) {
        Map<String, Tensor> weights = new LinkedHashMap<>();
        decoder.namedParameters().forEach((name, p) -> {
            float[] values = new float[Math.toIntExact(Arrays.stream(p.shape()).reduce(1, (a, b) -> a * b))];
            for (int i = 0; i < values.length; i++) {
                values[i] = 0.5f * (float) Math.sin(1.7 * i + Math.floorMod(name.hashCode(), 100));
            }
            weights.put(name, Tensor.of(values, p.shape()));
        });
        return weights;
    }

    private static WhisperDecoder decoder() {
        WhisperDecoder decoder = tiny();
        decoder.loadWeights(weights(decoder));
        decoder.eval();
        return decoder;
    }

    private static Tensor audio(int batch, int from) {
        float[] values = new float[batch * 5 * 8];
        for (int i = 0; i < values.length; i++) {
            values[i] = (float) Math.cos(i + from * 5 * 8);
        }
        return Tensor.of(values, batch, 5, 8);
    }

    private static float[] last(WhisperDecoder decoder, WhisperDecoder.Cache cache, int[]... ids) {
        try (Tensor logits = decoder.forward(ids, cache)) {
            return logits.floatArray();
        }
    }

    @Test
    public void testNamesFollowTheCheckpoint() {
        var names = new WhisperDecoder(TINY).namedParameters().keySet();
        assertTrue(names.containsAll(List.of("embed_tokens.weight", "embed_positions.weight",
                "layers.0.self_attn.q_proj.weight", "layers.0.encoder_attn.k_proj.weight",
                "layers.1.encoder_attn.out_proj.bias", "layers.1.encoder_attn_layer_norm.weight",
                "layers.1.self_attn_layer_norm.bias", "layers.1.fc2.bias", "layers.1.final_layer_norm.bias",
                "layer_norm.weight")), names.toString());
        assertFalse(names.contains("layers.0.encoder_attn.k_proj.bias"));
    }

    @Test
    public void testCachedStepsMatchOnePass() {
        WhisperDecoder decoder = decoder();
        int[] ids = {5, 1, 7, 2, 9, 3};
        try (var whole = decoder.newCache(audio(1, 0));
             var steps = decoder.newCache(audio(1, 0))) {
            float[] expected = last(decoder, whole, ids);
            assertEquals(20, expected.length);
            float[] actual = last(decoder, steps, Arrays.copyOf(ids, 3));
            for (int i = 3; i < ids.length; i++) {
                actual = last(decoder, steps, new int[] {ids[i]});
            }
            assertEquals(6, steps.length());
            assertArrayEquals(expected, actual, 1e-4f);
            assertThrows(IllegalArgumentException.class, () -> last(decoder, steps, new int[] {1})); // full
        }
    }

    @Test
    public void testBatchRowsAreIndependent() {
        WhisperDecoder decoder = decoder();
        try (var both = decoder.newCache(audio(2, 0));
             var second = decoder.newCache(audio(1, 1))) {
            float[] together = last(decoder, both, new int[] {5, 1}, new int[] {6, 2});
            float[] alone = last(decoder, second, new int[] {6, 2});
            assertArrayEquals(Arrays.copyOfRange(together, 20, 40), alone, 1e-4f);
            together = last(decoder, both, new int[] {3}, new int[] {4});
            alone = last(decoder, second, new int[] {4});
            assertArrayEquals(Arrays.copyOfRange(together, 20, 40), alone, 1e-4f);
        }
    }

    @Test
    public void testRejectsBadInput() {
        WhisperDecoder decoder = decoder();
        assertThrows(IllegalArgumentException.class, () -> decoder.newCache(Tensor.of(new float[5 * 4], 1, 5, 4)));
        try (var cache = decoder.newCache(audio(1, 0))) {
            assertThrows(IllegalArgumentException.class, () -> last(decoder, cache, new int[0]));
            assertThrows(IllegalArgumentException.class, () -> last(decoder, cache, new int[] {1}, new int[] {2}));
            last(decoder, cache, new int[] {1, 2});
            assertThrows(IllegalArgumentException.class, () -> last(decoder, cache, new int[] {3, 4}));
        }
    }

    @Test
    public void testLoadRejectsMissingUnexpectedAndMisshapenWeights() {
        WhisperDecoder decoder = tiny();
        var missing = weights(decoder);
        missing.remove("layers.1.encoder_attn.q_proj.weight");
        assertThrows(IllegalArgumentException.class, () -> decoder.loadWeights(missing));

        var unexpected = weights(decoder);
        unexpected.put("proj_out.weight", Tensor.of(new float[1], 1));
        assertThrows(IllegalArgumentException.class, () -> decoder.loadWeights(unexpected));

        var misshapen = weights(decoder);
        misshapen.put("layer_norm.weight", Tensor.of(new float[1], 1)); // would broadcast
        assertThrows(IllegalArgumentException.class, () -> decoder.loadWeights(misshapen));
    }
}
