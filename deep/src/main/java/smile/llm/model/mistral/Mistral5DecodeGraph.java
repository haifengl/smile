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
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;
import smile.torch.Native;

import static smile.llm.model.mistral.Mx.*;

/**
 * The CUDA graph of one rank's single-token decode step for a set of sessions. The graph reads the tokens and their
 * positions from two device tensors and updates the sessions' recurrent states and caches in place, so it stays valid
 * until a cache grows.
 *
 * @author Haifeng Li
 */
final class Mistral5DecodeGraph implements AutoCloseable {
    /**
     * The capture itself failed. It runs no collective, so the ranks are still in step and can go on eagerly; any
     * other failure here may have left them out of step.
     */
    static final class CaptureFailure extends RuntimeException {
        CaptureFailure(Throwable cause) {
            super("decode graph capture failed", cause);
        }
    }

    private final Device device;
    private final Tensor ids;
    private final Tensor at;
    private Tensor hidden;
    private Tensor logits;
    private MemorySegment graph;

    private Mistral5DecodeGraph(Device device, int batch) {
        this.device = device;
        this.ids = keep(Tensor.of(new long[batch], batch).to(device));
        this.at = keep(Tensor.of(new long[batch], batch).to(device));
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
     * @param barrier every rank finishes its eager rehearsal, whose collectives need all of them, before any rank
     *                starts to capture; {@code null} for one rank.
     */
    static Mistral5DecodeGraph capture(Mistral5Model model, Mistral5Model.Session[] batch, Device device,
                                       CyclicBarrier barrier) throws Exception {
        Mistral5DecodeGraph g = new Mistral5DecodeGraph(device, batch.length);
        g.fill(new long[batch.length], java.util.Arrays.stream(batch).mapToLong(Mistral5Model.Session::length).toArray());
        try (var guard = Tensor.noGradGuard()) {
            // a rehearsal lets the libraries set up their workspaces outside the capture; it must leave no trace
            // (the row it writes to the caches is overwritten by the first replay)
            for (var session : batch) {
                model.save(session);
            }
            try {
                Tensor[] warm = model.step(g.ids, g.at, batch);
                Aten.one("aten::sum", warm[1]).doubleValue();
                for (Tensor t : warm) {
                    t.close();
                }
            } finally {
                for (var session : batch) {
                    model.restore(session);
                }
            }
            if (barrier != null) {
                barrier.await(5, TimeUnit.MINUTES);
            }
            try {
                g.graph = Native.cudaGraphCreate();
                Native.cudaGraphCaptureBegin(g.graph, device.index());
                Tensor[] out;
                try {
                    out = model.step(g.ids, g.at, batch);
                } finally {
                    Native.cudaGraphCaptureEnd(g.graph);
                }
                g.hidden = keep(out[0]);
                g.logits = keep(out[1]);
            } catch (RuntimeException e) {
                throw new CaptureFailure(e);
            }
        }
        return g;
    }

    /** Runs the step and returns the logits, owned by the caller. */
    Tensor replay(long[] tokens, long[] positions) {
        fill(tokens, positions);
        Native.cudaGraphReplay(graph);
        return Aten.one("aten::clone", logits);
    }

    /** The hidden state of the last replay. */
    Tensor hidden() {
        return hidden;
    }

    @Override
    public void close() {
        if (graph != null) {
            Native.cudaGraphDestroy(graph);
            graph = null;
            hidden.close();
            logits.close();
        }
        ids.close();
        at.close();
    }
}
