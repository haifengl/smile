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
package smile.deep;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
// [example-imports]
import smile.deep.layer.Layer;
import smile.deep.layer.SequentialBlock;
import smile.deep.metric.Accuracy;
import smile.deep.optim.lr.LRScheduler;
import smile.deep.tensor.Tensor;
import smile.deep.train.EarlyStopping;
import smile.deep.train.ModelCheckpoint;
import smile.deep.train.ProgressLogger;
import smile.deep.train.Trainer;
import smile.math.MathEx;
// [example-imports-end]

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reference training example of {@code deep/README.md}: it runs, and the README copy of it
 * is the same code.
 *
 * @author Haifeng Li
 */
public class ReferenceExampleTest {
    static double train(Path dir) {
        // [example]
        // Two classes: whether the sum of four features is positive.
        MathEx.setSeed(1);
        Torch.manualSeed(1);
        float[][] x = new float[2000][4];
        int[] y = new int[x.length];
        for (int i = 0; i < x.length; i++) {
            double sum = 0;
            for (int j = 0; j < 4; j++) {
                x[i][j] = (float) MathEx.random(-1, 1);
                sum += x[i][j];
            }
            y[i] = sum > 0 ? 1 : 0;
        }

        var net = new SequentialBlock(Layer.relu(4, 32), Layer.linear(32, 2));
        Path best = dir.resolve("best.safetensors");

        try (var train = Dataset.of(x, y, 64);
             var test = Dataset.of(x, y, 256);
             var optimizer = Optimizer.adamW(net, 0.01).weightDecay(0.01).build();
             var trainer = Trainer.<SampleBatch>builder(net)
                     .optimizer(optimizer)
                     .scheduler(LRScheduler.warmupCosine(optimizer, 20, 160, 0.1))
                     .loss(Loss.crossEntropy())
                     .epochs(5)
                     .gradClipNorm(1.0)
                     .callback(new ProgressLogger())
                     .callback(new EarlyStopping("loss", 3, 0))
                     .callback(new ModelCheckpoint(best, "Accuracy"))
                     .build()) {
            trainer.fit(train, test, new Accuracy());
        }

        // The best weights, loaded into a fresh model.
        var restored = new SequentialBlock(Layer.relu(4, 32), Layer.linear(32, 2));
        restored.load(best.toString());
        restored.eval();
        var accuracy = new Accuracy();
        try (var test = Dataset.of(x, y, 256); var guard = Tensor.noGradGuard()) {
            for (SampleBatch batch : test) {
                try (batch; Tensor output = restored.apply(batch.data())) {
                    accuracy.update(output, batch.target());
                }
            }
        }
        // [example-end]
        return accuracy.compute();
    }

    @Test
    void theExampleLearns(@TempDir Path dir) {
        assertTrue(train(dir) > 0.95);
    }

    /** The lines between two markers, without their common indentation. */
    private static String between(String text, String start, String end) {
        int from = text.indexOf(start);
        int to = text.indexOf(end);
        assertTrue(from >= 0 && to > from, "missing markers " + start);
        return text.substring(text.indexOf('\n', from) + 1, text.lastIndexOf('\n', to)).stripIndent().strip();
    }

    private static final String SOURCE = "src/test/java/smile/deep/ReferenceExampleTest.java";

    /** The directory of the module, found above the compiled test, wherever the tests run from. */
    private static Path module() {
        try {
            Path path = Path.of(ReferenceExampleTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            while (path != null && !Files.exists(path.resolve(SOURCE))) path = path.getParent();
            assertNotNull(path, "the sources aren't above the compiled tests");
            return path;
        } catch (URISyntaxException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void theReadmeShowsTheExample() throws IOException {
        String source = Files.readString(module().resolve(SOURCE));
        String readme = Files.readString(module().resolve("README.md"));
        String code = between(source, "// [example-imports]\n", "// [example-imports-end]\n") + "\n\n"
                + between(source, "        // [example]\n", "        // [example-end]\n");
        String shown = between(readme, "<!-- reference-example -->", "<!-- reference-example-end -->");
        shown = Arrays.stream(shown.split("\n")).filter(line -> !line.startsWith("```"))
                .collect(Collectors.joining("\n")).strip();
        assertEquals(code, shown);
    }
}
