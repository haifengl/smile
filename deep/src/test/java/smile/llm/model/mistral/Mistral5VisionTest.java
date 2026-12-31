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
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.ContentPart;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import smile.torch.Aten;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Image input against the reference dumps of {@code deep/tools/mistral5_vision_oracle.py}: pixels, encoder features,
 * prompt ids and an answer about a picture. Opt-in: set {@code MISTRAL5_VISION} to the directory of the dumps and
 * {@code MISTRAL5_DIR} to the checkpoint.
 */
public class Mistral5VisionTest {
    private static BufferedImage image(Tensor array) {
        int h = (int) array.size(0);
        int w = (int) array.size(1);
        int c = (int) array.size(2);
        long[] values = array.to(ScalarType.Int64).contiguous().longArray();
        var image = new BufferedImage(w, h, c == 4 ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int at = (y * w + x) * c;
                int a = c == 4 ? (int) values[at + 3] : 255;
                image.setRGB(x, y, a << 24 | (int) values[at] << 16 | (int) values[at + 1] << 8 | (int) values[at + 2]);
            }
        }
        return image;
    }

    private static String url(BufferedImage image) throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    @Test
    public void testGivenReferenceImagesThenPixelsFeaturesAndPromptsMatch() throws Exception {
        String dumps = System.getenv("MISTRAL5_VISION");
        Assumptions.assumeTrue(dumps != null, "set MISTRAL5_VISION");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        JsonNode meta = new ObjectMapper().readTree(Files.readString(Path.of(dumps, "vision.json")));
        var params = Mistral5ModelArgs.Vision.from(dir);
        var processor = new Mistral5ImageProcessor(params.patchSize(), params.mergeSize(), params.maxImageSize());
        var tokenizer = Mistral5Tokenizer.of(dir);
        var encoder = new smile.llm.template.MistralChatEncoder();
        List<BufferedImage> images = new ArrayList<>();
        List<Mistral5ImageProcessor.Pixels> prepared = new ArrayList<>();
        var reference = SafeTensors.read(Path.of(dumps, "vision.safetensors").toString(), Device.CPU());
        try (var tower = new Mistral5Vision(dir, params, Device.CUDA((byte) 0))) {
            for (int i = 0; i < meta.get("images").asInt(); i++) {
                BufferedImage image = image(reference.tensors().get("image" + i));
                images.add(image);
                var pixels = processor.process(image);
                prepared.add(pixels);
                Tensor want = reference.tensors().get("pixels" + i);
                assertArrayEquals(want.shape(), new long[]{3, pixels.height(), pixels.width()}, "size of image " + i);
                float[] expected = want.contiguous().floatArray();
                double worst = 0;
                for (int j = 0; j < expected.length; j++) {
                    worst = Math.max(worst, Math.abs(expected[j] - pixels.pixels()[j]));
                }
                Tensor features = tower.encode(pixels).to(Device.CPU()).to(ScalarType.Float);
                Tensor oracle = reference.tensors().get("features" + i);
                double relative = Aten.one("aten::linalg_vector_norm",
                        Aten.one("aten::sub.Tensor", features, oracle), 2.0).doubleValue()
                        / Aten.one("aten::linalg_vector_norm", oracle, 2.0).doubleValue();
                System.out.printf("image %d: %dx%d, worst pixel difference %.1e, features relL2 %.2e%n",
                        i, pixels.width(), pixels.height(), worst, relative);
                assertTrue(worst < 1e-3, "pixels of image " + i + " differ by " + worst);
                assertTrue(relative < 2e-3, "features of image " + i + " differ by " + relative);
            }
        }
        {
            int d = 0;
            for (JsonNode dialog : meta.get("dialogs")) {
                List<Message> messages = new ArrayList<>();
                List<int[]> grids = new ArrayList<>();
                for (JsonNode message : dialog) {
                    List<ContentPart> parts = new ArrayList<>();
                    for (JsonNode part : message.get(1)) {
                        if (part.isString()) {
                            parts.add(new TextPart(part.asString()));
                        } else {
                            var pixels = prepared.get(part.asInt());
                            parts.add(new ImageUrlPart(url(images.get(part.asInt()))));
                            grids.add(new int[]{pixels.gridWidth(), pixels.gridHeight()});
                        }
                    }
                    messages.add(new Message(Role.valueOf(message.get(0).asString()), parts));
                }
                int[] ids = encoder.encodeIds(messages, null, grids, tokenizer::specialId, tokenizer::encode);
                int[] expected = Arrays.stream(reference.tensors().get("ids" + d).contiguous().longArray())
                        .mapToInt(v -> (int) v).toArray();
                assertArrayEquals(expected, ids, "dialog " + d);
                d++;
            }
            System.out.println(d + " dialogs match mistral-common");
        }
    }
}
