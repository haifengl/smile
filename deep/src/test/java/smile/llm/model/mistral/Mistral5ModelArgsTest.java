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

import java.util.Arrays;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import smile.llm.model.mistral.Mistral5ModelArgs.FeedForward;
import smile.llm.model.mistral.Mistral5ModelArgs.Mixer;

import static org.junit.jupiter.api.Assertions.*;

/** Tests of the block layout of {@link Mistral5ModelArgs}, on the pattern of Mistral 5 Flash. */
public class Mistral5ModelArgsTest {
    private static final String FLASH = "M-M-M*EMEMEM*EMEMEM*EMEMEM*EMEMEM*EMEMEM*EMEMEM*EMEMEMEM*EMEMEM*EMEMEM"
            + "*EMEMEM*EMEMEM*EMEM-M-";

    private static int[] where(Mistral5ModelArgs.Block[] blocks, java.util.function.Predicate<Mistral5ModelArgs.Block> p) {
        return IntStream.range(0, blocks.length).filter(i -> p.test(blocks[i])).toArray();
    }

    @Test
    public void testGivenFlashPatternThenBlocksMatchTheDesign() {
        var blocks = Mistral5ModelArgs.blocks(FLASH);
        assertEquals(92, FLASH.length());
        assertEquals(52, blocks.length);
        assertArrayEquals(new int[]{3, 7, 11, 15, 19, 23, 27, 32, 36, 40, 44, 48},
                where(blocks, b -> b.mixer() == Mixer.DSA));
        assertArrayEquals(new int[]{0, 1, 50, 51}, where(blocks, b -> b.ffn() == FeedForward.DENSE));
        assertArrayEquals(new int[]{2, 6, 10, 14, 18, 22, 26, 31, 35, 39, 43, 47},
                where(blocks, b -> b.ffn() == FeedForward.NONE));
        assertEquals(36, where(blocks, b -> b.ffn() == FeedForward.MOE).length);
        // experts are stored with the mixer, a dense network under its own sublayer index
        assertEquals(1, blocks[0].ffnIndex());
        assertEquals(5, blocks[3].mixerIndex());
        assertEquals(5, blocks[3].ffnIndex());
    }

    @Test
    public void testGivenFeedForwardWithoutMixerThenRejected() {
        assertThrows(IllegalArgumentException.class, () -> Mistral5ModelArgs.blocks("-M"));
        assertThrows(IllegalArgumentException.class, () -> Mistral5ModelArgs.blocks("M-E"));
        assertThrows(IllegalArgumentException.class, () -> Mistral5ModelArgs.blocks("MX"));
    }
}
