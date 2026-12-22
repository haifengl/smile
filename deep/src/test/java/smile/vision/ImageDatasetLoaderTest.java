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
package smile.vision;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.deep.tensor.Tensor;
import smile.math.MathEx;
import smile.vision.transform.Transform;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code ImageDataset} on small generated images.
 *
 * @author Haifeng Li
 */
public class ImageDatasetLoaderTest {
    /** Images whose red channel tells them apart. */
    private static void images(Path root) throws IOException {
        for (int i = 0; i < 10; i++) {
            Path directory = Files.createDirectories(root.resolve("class" + (i % 2)));
            var image = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
            for (int x = 0; x < 8; x++) {
                for (int y = 0; y < 8; y++) image.setRGB(x, y, (20 * i) << 16);
            }
            ImageIO.write(image, "png", directory.resolve(i + ".png").toFile());
        }
    }

    /** One value per image: its red channel. */
    private static final Transform RED = images -> {
        float[] values = new float[images.length];
        for (int i = 0; i < images.length; i++) {
            values[i] = (images[i].getRGB(0, 0) >> 16) & 0xFF;
        }
        return Tensor.of(values, images.length);
    };

    private static List<Float> epoch(ImageDataset data) {
        var values = new ArrayList<Float>();
        for (var batch : data) {
            try (batch) {
                float[] red = batch.data().floatArray();
                long[] label = batch.target().longArray();
                for (int i = 0; i < red.length; i++) {
                    assertEquals((long) (red[i] / 20) % 2, label[i]);
                    values.add(red[i]);
                }
            }
        }
        return values;
    }

    private static ImageDataset dataset(Path root, long seed, int workers) throws IOException {
        MathEx.setSeed(seed);
        return new ImageDataset(root.toString(), 3, RED, label -> label.endsWith("1") ? 1 : 0, workers);
    }

    @Test
    public void testOrderResumeAndClose(@TempDir Path root) throws IOException {
        images(root);
        try (var data = dataset(root, 1, 1); var more = dataset(root, 1, 3); var other = dataset(root, 2, 3)) {
            assertEquals(10, data.size());
            var first = epoch(data);
            assertEquals(10, first.stream().distinct().count());
            assertEquals(first, epoch(more));

            var batches = data.iterator();
            batches.next().close();
            var state = data.state();
            var rest = new ArrayList<Float>();
            while (batches.hasNext()) {
                try (var batch = batches.next()) {
                    for (float v : batch.data().floatArray()) rest.add(v);
                }
            }
            other.restore(state);
            assertEquals(rest, epoch(other));
        }
    }

    @Test
    public void testUnreadableImageFails(@TempDir Path root) throws IOException {
        images(root);
        Files.writeString(root.resolve("class0/bad.png"), "not an image");
        try (var data = dataset(root, 1, 2)) {
            assertThrows(java.io.UncheckedIOException.class, () -> epoch(data));
        }
    }
}
