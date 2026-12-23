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

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import smile.deep.amp.Autocast;
import smile.deep.layer.DropoutLayer;
import smile.deep.layer.Layer;
import smile.deep.layer.LinearLayer;
import smile.deep.layer.SequentialBlock;
import smile.deep.tensor.Device;
import smile.deep.tensor.DeviceType;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.util.AutoScope;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Activation checkpointing: the same gradients as without it, in less memory.
 *
 * @author Haifeng Li
 */
public class CheckpointTest {
    private static final int BLOCKS = 24;

    /** A 24-block MLP, each block a linear layer and dropout. */
    private static List<Layer> blocks(Device device, int width) {
        List<Layer> blocks = new ArrayList<>();
        for (int i = 0; i < BLOCKS; i++) {
            var block = new SequentialBlock(new LinearLayer(width, width), new DropoutLayer(0.2));
            block.to(device);
            blocks.add(block);
        }
        return blocks;
    }

    private record Result(float[] output, List<float[]> grads, float next) {
    }

    private static float[] floats(Tensor t) {
        return t.to(Device.CPU()).to(ScalarType.Float).contiguous().floatArray();
    }

    /** A training step from a seed; segments 0 means no checkpointing. */
    private static Result step(List<Layer> blocks, Tensor x, int segments, boolean amp) {
        blocks.forEach(b -> b.parameters().forEach(p -> p.zeroGrad(true)));
        Torch.manualSeed(7);
        Tensor y;
        try (var autocast = amp ? Autocast.enable(DeviceType.CUDA, ScalarType.BFloat16) : null) {
            if (segments == 0) {
                y = x;
                for (Layer block : blocks) y = block.apply(y);
            } else {
                y = Checkpoint.sequential(blocks, segments, x);
            }
        }
        y.to(ScalarType.Float).pow(2).mean().backward();
        List<float[]> grads = new ArrayList<>();
        blocks.forEach(b -> b.parameters().forEach(p -> grads.add(floats(p.grad().orElseThrow()))));
        // The random state after the step is the same too.
        float next = floats(Tensor.rand(new Tensor.Options().device(x.device()), 1))[0];
        return new Result(floats(y), grads, next);
    }

    private static void assertSame(Result expected, Result actual) {
        assertArrayEquals(expected.output, actual.output, 0);
        assertEquals(expected.grads.size(), actual.grads.size());
        for (int i = 0; i < expected.grads.size(); i++) {
            assertArrayEquals(expected.grads.get(i), actual.grads.get(i), 0, "gradient " + i);
        }
        assertEquals(expected.next, actual.next);
    }

    private static void identical(Device device, boolean amp) {
        var blocks = blocks(device, 16);
        Tensor x = Tensor.randn(8, 16).to(device);
        Result plain = step(blocks, x, 0, amp);
        // The input needs no gradient: the first segment's parameters must still get theirs.
        assertSame(plain, step(blocks, x, 4, amp));
        assertSame(plain, step(blocks, x, BLOCKS, amp));
    }

    @Test
    void sameGradientsWithDropout() {
        identical(Device.CPU(), false);
    }

    @Test
    void sameGradientsWithDropoutOnCuda() {
        assumeTrue(CUDA.isAvailable());
        identical(Device.CUDA(), false);
        identical(Device.CUDA(), true);
    }

    @Test
    void inputGradientsAndMisuse() {
        Tensor x = Tensor.of(new float[] {1, 2}, 2).setRequireGrad(true);
        Tensor w = Tensor.of(new float[] {3, 4}, 2).setRequireGrad(true);
        Tensor index = Tensor.of(new long[] {1}, 1);
        Checkpoint.run(in -> in[0].mul(w).indexSelect(0, in[1]).sum(), x, index).backward();
        assertArrayEquals(new float[] {0, 4}, floats(x.grad().orElseThrow()), 0);
        assertArrayEquals(new float[] {0, 2}, floats(w.grad().orElseThrow()), 0);

        var grad = assertThrows(RuntimeException.class,
                () -> Autograd.grad(Checkpoint.run(in -> in[0].mul(w).sum(), x), x));
        assertTrue(grad.getMessage().contains("not Autograd.grad"), grad.getMessage());
        var graph = assertThrows(RuntimeException.class,
                () -> Checkpoint.run(in -> in[0].mul(w).sum(), x).backward(null, false, true));
        assertTrue(graph.getMessage().contains("createGraph"), graph.getMessage());

        // Without autograd it just runs.
        try (var guard = Tensor.noGradGuard()) {
            assertEquals(11f, Checkpoint.run(in -> in[0].mul(w).sum(), x).floatValue());
        }
    }

    /** The GPU memory that the forward pass leaves allocated. */
    private static long activations(List<Layer> blocks, Tensor x, int segments) {
        try (AutoScope scope = new AutoScope()) {
            Tensor.push(scope);
            try {
                long before = CUDA.allocatorStats(0)[0];
                Tensor y = x;
                if (segments == 0) {
                    for (Layer block : blocks) y = block.apply(y);
                } else {
                    y = Checkpoint.sequential(blocks, segments, x);
                }
                Tensor loss = y.pow(2).mean();
                long used = CUDA.allocatorStats(0)[0] - before;
                loss.backward();
                return used;
            } finally {
                Tensor.pop();
            }
        }
    }

    @Test
    void usesLessActivationMemoryOnCuda() {
        assumeTrue(CUDA.isAvailable());
        var blocks = blocks(Device.CUDA(), 256);
        Tensor x = Tensor.randn(1024, 256).to(Device.CUDA());
        activations(blocks, x, 0); // allocates the gradients
        long plain = activations(blocks, x, 0);
        long checkpointed = activations(blocks, x, 4);
        System.out.printf("activations: %.1f MB, checkpointed %.1f MB%n", plain / 1E6, checkpointed / 1E6);
        assertTrue(checkpointed <= 0.7 * plain, plain + " -> " + checkpointed);
    }
}
