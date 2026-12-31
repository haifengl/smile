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

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.llm.template.MistralChatEncoder;

import static org.junit.jupiter.api.Assertions.*;

/** Image preprocessing against OpenCV values, and the place of images in the prompt. */
public class Mistral5ImageProcessorTest {
    /** The inputs the reference values were computed for: {@code 37 i mod 101}. */
    private static void assertResize(int sw, int sh, int w, int h, float... expected) {
        float[] in = new float[sw * sh];
        for (int i = 0; i < in.length; i++) {
            in[i] = i * 37 % 101;
        }
        assertArrayEquals(expected, Mistral5ImageProcessor.resize(in, sw, sh, w, h), 1e-4f,
                sw + "x" + sh + " to " + w + "x" + h);
    }

    @Test
    public void testGivenSizesWhenResizedThenOpenCvInterAreaIsMatched() {
        // enlarging: a linear interpolation with OpenCV's area weights
        assertResize(3, 2, 4, 4, 0.000000f, 24.666668f, 49.333336f, 74.000000f, 0.000000f, 24.666668f, 49.333336f,
                74.000000f, 10.000000f, 34.666668f, 59.333332f, 84.000000f, 10.000000f, 34.666668f, 59.333332f,
                84.000000f);
        // shrinking by whole and by fractional factors: averages over areas
        assertResize(6, 4, 3, 2, 28.500000f, 52.000000f, 50.250000f, 68.500000f, 41.500000f, 39.750000f);
        assertResize(7, 5, 3, 2, 46.057144f, 41.171432f, 53.600002f, 44.342857f, 56.771431f, 51.885719f);
        // one side shrinks and the other grows: the linear kind
        assertResize(5, 2, 3, 4, 14.800000f, 66.599998f, 32.200001f, 14.800000f, 66.599998f, 32.200001f, 58.400002f,
                49.600002f, 55.599998f, 58.400002f, 49.600002f, 55.599998f);
    }

    @Test
    public void testGivenImageWhenProcessedThenTheGridCoversItAndTransparencyIsWhite() {
        var processor = new Mistral5ImageProcessor(14, 2, 1540);
        assertArrayEquals(new int[]{1, 1}, processor.grid(5, 3));
        assertArrayEquals(new int[]{4, 3}, processor.grid(100, 60));
        assertArrayEquals(new int[]{55, 37}, processor.grid(3000, 2000));
        assertArrayEquals(new int[]{55, 1}, processor.grid(100_000, 10));
        var image = new BufferedImage(10, 10, BufferedImage.TYPE_INT_ARGB);    // fully transparent black
        var pixels = processor.process(image);
        assertEquals(28, pixels.width());
        assertEquals((1f - 0.48145466f) / 0.26862954f, pixels.pixels()[0], 1e-5f);
        assertThrows(IllegalArgumentException.class, () -> processor.grid(0, 5));
    }

    private static String layout(List<int[]> grids, Message... messages) {
        var out = new ArrayList<String>();
        for (var segment : new MistralChatEncoder().encode(List.of(messages), null, grids)) {
            if (!segment.control()) {
                out.add("'" + segment.text().replace("\n", "|") + "'");
            } else if (segment.text().startsWith("[IMG")) {
                out.add(segment.text());
            }
        }
        // the first quoted text is the model settings
        return String.join(" ", out.subList(1, out.size()));
    }

    private static Message user(Object... parts) {
        var list = new ArrayList<smile.llm.ContentPart>();
        for (Object part : parts) {
            list.add(part.equals(0) ? new ImageUrlPart("data:,x") : new TextPart(part.toString()));
        }
        return new Message(Role.user, list);
    }

    @Test
    public void testGivenImagesWhenEncodedThenTheyAreLaidOutAsMistralCommonDoes() {
        List<int[]> one = List.of(new int[]{2, 2});
        String image = "[IMG] [IMG] [IMG_BREAK] [IMG] [IMG] [IMG_END]";
        // a lone text before a lone image changes places with it
        assertEquals(image + " 'what?'", layout(one, user("what?", 0)));
        assertEquals(image + " 'what?'", layout(one, user(0, "what?")));
        // texts of different messages are joined with a blank line, those of one message are not
        assertEquals(image + " 'al||pha'", layout(one, user("al"), user("pha", 0)));
        assertEquals(image + " 'alpha'", layout(one, user("al", "pha", 0)));
        assertEquals("'a' " + image + " 'b'", layout(one, user("a", 0, "b")));
        // an image without its grid, and a grid without an image
        assertThrows(IllegalArgumentException.class, () -> layout(List.of(), user(0)));
        assertThrows(IllegalArgumentException.class, () -> layout(one, user("no image")));
    }
}
