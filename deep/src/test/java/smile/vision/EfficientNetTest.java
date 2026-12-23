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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.Loss;
import smile.deep.Optimizer;
import smile.deep.metric.Accuracy;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import org.junit.jupiter.api.*;
import smile.util.function.TimeFunction;
import smile.vision.transform.Transform;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integration tests for {@link EfficientNet}. These tests require pre-trained
 * model weights and a local copy of ImageNet-mini; they are tagged
 * {@code @Tag("integration")} so they can be excluded from fast CI runs:
 * <pre>{@code ./gradlew :deep:test -DexcludeTags=integration}</pre>
 *
 * @author Haifeng Li
 */
@Tag("integration")
public class EfficientNetTest {
    /** The pre-trained V2S weights are required by both tests but not committed to the repository. */
    private static final Path V2S_WEIGHTS = Path.of("model/EfficientNet/efficientnet_v2_s.safetensors");

    @Test
    public void testGivenEfficientNetV2SWhenForwardOnPandaAndLennaThenTop1MatchesExpected() throws IOException {
        assumeTrue(Files.isRegularFile(V2S_WEIGHTS),
                "pre-trained weights not found: " + V2S_WEIGHTS
                        + "; generate them with bin/convert-efficientnet.py");
        Device device = Device.preferredDevice();

        var model = EfficientNet.V2S();
        model.to(device);
        model.eval();

        var lenna = ImageIO.read(Path.of("deep/src/test/resources/data/image/Lenna.png").toFile());
        var panda = ImageIO.read(Path.of("deep/src/test/resources/data/image/panda.jpg").toFile());

        try (var __ = Tensor.noGradGuard();
             var output = model.forward(lenna, panda)) {
            var top5 = output.topk(5);
            try (var values = top5._1();
                 var indices = top5._2();
                 var indicesCPU = indices.to(Device.CPU())) {
                 // Verify top-1 predictions
                 assertEquals(515, indicesCPU.getInt(0, 0), "Lenna top-1 class should be 515");
                 assertEquals(388, indicesCPU.getInt(1, 0), "Panda top-1 class should be 388");
            }
        }
    }

    @Test
    public void testGivenEfficientNetV2SWhenTrainingOneEpochThenNoException() throws IOException {
        assumeTrue(Files.isRegularFile(V2S_WEIGHTS),
                "pre-trained weights not found: " + V2S_WEIGHTS
                        + "; generate them with bin/convert-efficientnet.py");
        if (!Files.exists(Path.of("data/imagenet-mini"))) {
            System.out.println("ImageNet-mini dataset not found, skipping EfficientNet training test.");
            return;
        }

        var model = EfficientNet.V2S();
        var transform = Transform.classification(384, 384);
        try (var data = new ImageDataset("data/imagenet-mini/train", 64, transform, ImageNet.folder2Target);
             var test = new ImageDataset("data/imagenet-mini/val",   16, transform, ImageNet.folder2Target)) {

            var schedule = TimeFunction.piecewise(new int[]{50000},
                    TimeFunction.linear(0.0001, 50000, 0.01),
                    TimeFunction.cosine(0.0001, 50000, 0.01));
            Optimizer optimizer = Optimizer.rmsprop(model.net(), 0.0001).option("alpha", 0.9).option("eps", 1E-07)
                    .weightDecay(1E-05).option("momentum", 0.9).build();
            model.setScheduler(LRScheduler.schedule(optimizer, schedule));
            // Should complete without throwing
            assertDoesNotThrow(() -> model.train(1, optimizer, Loss.nll(), data.sample(640), test.sample(160), null, new Accuracy()));
        }
    }
}
