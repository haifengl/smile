/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.inkling;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The prefix-cache key of an image prompt ({@link InklingMultimodal#mediaCacheKey}): image placeholders are keyed by the
 * image's content and the tile position, text ids are untouched, and the key works with {@link InklingPrefixCache}
 * (no GPU, no tensors).
 *
 * @author Haifeng Li
 */
public class InklingMediaKeyTest {
    private static final int IMAGE = 7;
    private static final String KEY_A = "00112233445566778899aabbccddeeff";
    private static final String KEY_B = "ffeeddccbbaa99887766554433221100";
    /** A 2 x 3 tile grid: 6 placeholders. */
    private static final int[] GRID = {1, 2, 3};

    private static int[] prompt(int before, int tiles, int after, int textSeed) {
        int[] ids = new int[before + tiles + after];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = i >= before && i < before + tiles ? IMAGE : 100 + (i >= before + tiles ? textSeed : 0) + i;
        }
        return ids;
    }

    private static class Fake implements InklingPrefixCache.Payload {
        @Override
        public long bytes() {
            return 1;
        }

        @Override
        public void close() {
        }
    }

    @Test
    public void testGivenImagePromptThenOnlyPlaceholdersChangeAndBecomeNegative() {
        int[] ids = prompt(5, 6, 4, 0);
        int[] key = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        assertEquals(ids.length, key.length);
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == IMAGE) {
                assertTrue(key[i] < 0, "placeholder " + i + " must become negative");
            } else {
                assertEquals(ids[i], key[i], "text id " + i + " must not change");
            }
        }
        assertNotSame(ids, key);
        assertEquals(IMAGE, ids[5], "the input ids are not modified");
    }

    @Test
    public void testGivenSameImageThenKeyIsDeterministicAndTilesAreDistinct() {
        int[] ids = prompt(3, 6, 3, 0);
        int[] a = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        int[] b = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        assertArrayEquals(a, b);
        Set<Integer> tiles = new HashSet<>();
        for (int i = 3; i < 9; i++) {
            tiles.add(a[i]);
        }
        assertEquals(6, tiles.size(), "every tile position of an image gets its own id");
    }

    @Test
    public void testGivenDifferentImagesThenKeysDiffer() {
        int[] ids = prompt(3, 6, 3, 0);
        int[] a = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        int[] b = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_B});
        for (int i = 3; i < 9; i++) {
            assertNotEquals(a[i], b[i]);
        }
    }

    @Test
    public void testGivenTwoImagesThenEachIsKeyedByItsOwnContentAndGrid() {
        int[][] grids = {GRID, {1, 1, 2}};                  // 6 + 2 placeholders
        int[] ids = new int[10];
        Arrays.fill(ids, 50);
        for (int i = 1; i < 7; i++) ids[i] = IMAGE;          // first image
        for (int i = 8; i < 10; i++) ids[i] = IMAGE;         // second image
        int[] key = InklingMultimodal.mediaCacheKey(ids, IMAGE, grids, new String[]{KEY_A, KEY_B});
        int[] swapped = InklingMultimodal.mediaCacheKey(ids, IMAGE, grids, new String[]{KEY_B, KEY_A});
        assertNotEquals(key[1], swapped[1], "swapping the images changes the key");
        assertNotEquals(key[8], swapped[8]);
        assertEquals(50, key[0]);
        assertEquals(50, key[7]);
        Set<Integer> all = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            if (ids[i] == IMAGE) all.add(key[i]);
        }
        assertEquals(8, all.size());
    }

    @Test
    public void testGivenTextPromptThenKeyEqualsIds() {
        int[] ids = {1, 2, 3, 4};
        assertArrayEquals(ids, InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[0][], new String[0]));
    }

    @Test
    public void testGivenSameImageAndDifferentQuestionThenPrefixCacheResumesAfterTheImage() {
        // same system text + same image, different question
        int[] first = prompt(300, 6, 50, 0);
        int[] second = prompt(300, 6, 50, 1000);              // text after the image differs
        int[] k1 = InklingMultimodal.mediaCacheKey(first, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        int[] k2 = InklingMultimodal.mediaCacheKey(second, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        int mediaEnd = 306;                                   // just after the last image token
        InklingPrefixCache cache = new InklingPrefixCache(1000);
        cache.put(Arrays.copyOf(k1, mediaEnd), new Fake());
        InklingPrefixCache.Entry hit = cache.acquire(k2, k2.length - 1);
        assertNotNull(hit);
        assertEquals(mediaEnd, hit.length(), "the second question resumes right after the image");
        cache.release(hit);
    }

    @Test
    public void testGivenOtherImageThenPrefixCacheDoesNotMatchAcrossTheImage() {
        int[] ids = prompt(300, 6, 50, 0);
        int[] kA = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_A});
        int[] kB = InklingMultimodal.mediaCacheKey(ids, IMAGE, new int[][]{GRID}, new String[]{KEY_B});
        InklingPrefixCache cache = new InklingPrefixCache(1000);
        cache.put(Arrays.copyOf(kA, 330), new Fake());
        cache.put(Arrays.copyOf(kA, 300), new Fake());        // text only, before the image
        InklingPrefixCache.Entry hit = cache.acquire(kB, kB.length - 1);
        assertNotNull(hit, "the text before the image is still shared");
        assertEquals(300, hit.length(), "but never a prefix that includes the other image");
        cache.release(hit);

        // the plain ids would have matched the wrong image: placeholders are the same for every image
        InklingPrefixCache plain = new InklingPrefixCache(1000);
        plain.put(Arrays.copyOf(ids, 330), new Fake());
        assertNotNull(plain.acquire(ids, ids.length - 1));
    }
}
