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

import java.lang.foreign.MemorySegment;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.Native;

import static smile.llm.model.mistral.Mx.*;

/**
 * The CUDA graph of one step of a rank: a decode step, a round of drafts or a verify. A step reads its tokens and their
 * positions from device tensors, which {@link #replay} fills, and updates the sessions' recurrent states and caches in
 * place, so its graph stays valid until a cache grows.
 *
 * @author Haifeng Li
 */
final class Mistral5Graph implements AutoCloseable {
    /**
     * The capture itself failed. It runs no collective, so the ranks are still in step and can go on eagerly; any
     * other failure here may have left them out of step.
     */
    static final class CaptureFailure extends RuntimeException {
        CaptureFailure(Throwable cause) {
            super("CUDA graph capture failed", cause);
        }
    }

    /** A step: the tokens in {@code ids} at the positions {@code at} in, the outputs of the step out. */
    interface Step {
        Tensor[] run(Tensor ids, Tensor at);
    }

    private final Device device;
    private final Tensor ids;
    private final Tensor at;
    private Tensor[] outputs;
    private MemorySegment graph;

    private Mistral5Graph(Device device, int tokens, int positions) {
        this.device = device;
        this.ids = keep(Tensor.of(new long[tokens], tokens).to(device));
        this.at = keep(Tensor.of(new long[positions], positions).to(device));
    }

    private void fill(long[] tokens, long[] positions) {
        try (Tensor t = Tensor.of(tokens, tokens.length).to(device);
             Tensor p = Tensor.of(positions, positions.length).to(device)) {
            Native.copy_(ids, t);
            Native.copy_(at, p);
        }
    }

    /**
     * Captures the graph on the rank's thread. The ranks of a group capture together: the step has collectives.
     *
     * @param tokens    the number of tokens a step takes.
     * @param positions the positions of a rehearsal of the step, which also set the number of positions.
     * @param save      remembers the recurrent states, and {@code restore} brings them back: a rehearsal, which lets
     *                  the libraries set up their workspaces outside the capture, must leave no trace.
     * @param barrier   every rank finishes its rehearsal, whose collectives need all of them, before any rank starts
     *                  to capture; {@code null} for one rank.
     */
    static Mistral5Graph capture(Device device, int tokens, long[] positions, Step step, Runnable save,
                                 Runnable restore, CyclicBarrier barrier) throws Exception {
        Mistral5Graph g = new Mistral5Graph(device, tokens, positions.length);
        g.fill(new long[tokens], positions);
        try (var guard = Tensor.noGradGuard()) {
            save.run();
            try {
                Tensor[] warm = step.run(g.ids, g.at);
                Aten.one("aten::sum", warm[warm.length - 1]).doubleValue();
                for (Tensor t : warm) {
                    t.close();
                }
            } finally {
                restore.run();
            }
            if (barrier != null) {
                barrier.await(5, TimeUnit.MINUTES);
            }
            try {
                g.graph = Native.cudaGraphCreate();
                Native.cudaGraphCaptureBegin(g.graph, device.index());
                Tensor[] out;
                try {
                    out = step.run(g.ids, g.at);
                } finally {
                    Native.cudaGraphCaptureEnd(g.graph);
                }
                for (Tensor t : out) {
                    keep(t);
                }
                g.outputs = out;
            } catch (RuntimeException e) {
                throw new CaptureFailure(e);
            }
        }
        return g;
    }

    /** Runs the step and returns its last output, owned by the caller. */
    Tensor replay(long[] tokens, long[] positions) {
        fill(tokens, positions);
        Native.cudaGraphReplay(graph);
        return Aten.one("aten::clone", outputs[outputs.length - 1]);
    }

    /** An output of the last replay, a view of the graph's buffer. */
    Tensor output(int i) {
        return outputs[i];
    }

    @Override
    public void close() {
        if (graph != null) {
            Native.cudaGraphDestroy(graph);
            graph = null;
            for (Tensor t : outputs) {
                t.close();
            }
        }
        ids.close();
        at.close();
    }
}
