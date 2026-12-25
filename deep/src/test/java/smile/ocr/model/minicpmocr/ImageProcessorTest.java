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
package smile.ocr.model.minicpmocr;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class ImageProcessorTest {

    @Test
    public void testGridAndSizes() {
        // The grids and patch counts that transformers gives for these sizes.
        assertNull(ImageProcessor.grid(24, 60));
        assertNull(ImageProcessor.grid(448, 448));
        assertArrayEquals(new int[] {1, 2}, ImageProcessor.grid(450, 900));
        assertArrayEquals(new int[] {280, 700}, ImageProcessor.bestSize(24, 60, true));
        var patches = ImageProcessor.process(new ImageProcessor.Rgb(900, 450, new byte[900 * 450 * 3]));
        assertArrayEquals(new int[] {22, 46}, patches.sizes()[0]);
        assertArrayEquals(new int[] {32, 32}, patches.sizes()[1]);
        assertEquals(3, patches.sizes().length);
        assertEquals((22 * 46 + 2 * 32 * 32) * 588, patches.pixels().length);
        assertEquals(-1.0f, patches.pixels()[0]);
    }

    @Test
    public void testResizeKeepsAConstantImage() {
        byte[] data = new byte[100 * 50 * 3];
        java.util.Arrays.fill(data, (byte) 200);
        var resized = ImageProcessor.resize(new ImageProcessor.Rgb(100, 50, data), 37, 91);
        for (byte value : resized.data()) {
            assertEquals((byte) 200, value);
        }
    }

    @Test
    public void testOrientations() {
        // A 2 x 1 image with red on the left and blue on the right.
        var image = new ImageProcessor.Rgb(2, 1, new byte[] {1, 0, 0, 2, 0, 0});
        int[][] expected = {{1, 2}, {2, 1}, {2, 1}, {1, 2}, {1, 2}, {1, 2}, {2, 1}, {2, 1}};
        for (int orientation = 1; orientation <= 8; orientation++) {
            var turned = ImageProcessor.orient(image, orientation);
            assertEquals(orientation >= 5 ? 1 : 2, turned.width());
            assertEquals(expected[orientation - 1][0], turned.data()[0], "orientation " + orientation);
            assertEquals(expected[orientation - 1][1], turned.data()[3], "orientation " + orientation);
        }
    }

    @Test
    public void testGrayscaleSamplesAreKept() throws IOException {
        var gray = new BufferedImage(4, 4, BufferedImage.TYPE_BYTE_GRAY);
        gray.getRaster().setSample(0, 0, 0, 100);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(gray, "png", bytes);
        assertEquals(100, ImageProcessor.decode(bytes.toByteArray()).data()[0]);
        assertThrows(IOException.class, () -> ImageProcessor.decode(new byte[] {1, 2, 3}));
    }
}
