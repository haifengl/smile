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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.SafeTensors;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.llm.parallel.ParallelConfig;
import smile.llm.parallel.TensorParallelGroup;
import smile.torch.Aten;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Java reference path against the traces of {@code deep/tools/mistral5_oracle.py dump}: the prompt is fed in one
 * pass except the last few tokens, which are decoded one at a time, so the carried state is checked too.
 *
 * <p>Dumps must be of raw text: inside a chat user turn the model amplifies single rounding steps. Over all 52 blocks
 * the oracle differs from itself (another prefill length) by about 0.1 in the hidden state and 0.35 in the streams of
 * the last block, hence the tolerance for a
 * full model ({@code MISTRAL5_TOL} overrides).
 *
 * <p>Opt-in: set {@code MISTRAL5_DUMP} to the dump file, {@code MISTRAL5_DIR} to the checkpoint,
 * {@code MISTRAL5_TP} to the number of tensor-parallel ranks (unset: blocks spread over all GPUs) and
 * {@code MISTRAL5_BLOCKS} to the number of blocks of the dump (0 for all). Needs GPUs.
 *
 * <p>With {@code MISTRAL5_GRAPH=1} (ranks required) the decode graph is checked against eager decoding as well: on the
 * dump's tokens, again with a reused session, and across a growth of the caches.
 */
public class Mistral5SliceTest {
    private static final int DECODE = 4;
    private static final int FULL_BLOCKS = 52;

    private static int ranks() {
        return Integer.parseInt(System.getenv().getOrDefault("MISTRAL5_TP", "0"));
    }

    private static double rel(Tensor got, Tensor want) {
        Tensor a = got.to(ScalarType.Float);
        Tensor b = want.to(ScalarType.Float);
        double num = Aten.one("aten::linalg_vector_norm", Aten.one("aten::sub.Tensor", a, b), 2.0).doubleValue();
        double den = Aten.one("aten::linalg_vector_norm", b, 2.0).doubleValue();
        return num / Math.max(den, 1e-30);
    }

    private static Tensor rows(Tensor t, long from, long count) {
        return Aten.one("aten::narrow", t, 0L, from, count);
    }

    @Test
    public void testGivenOracleDumpThenBlocksAndLogitsMatch() throws Exception {
        String dump = System.getenv("MISTRAL5_DUMP");
        Assumptions.assumeTrue(dump != null && Files.exists(Path.of(dump)), "set MISTRAL5_DUMP");
        Path dir = Path.of(System.getenv().getOrDefault("MISTRAL5_DIR", "model/mistral5-flash"));
        int layers = Integer.parseInt(System.getenv().getOrDefault("MISTRAL5_BLOCKS", "0"));
        double tolerance = Double.parseDouble(System.getenv().getOrDefault("MISTRAL5_TOL", layers == 0 ? "0.4" : "0.02"));

        Map<String, Tensor> want = SafeTensors.read(dump, Device.CPU()).tensors();
        long[] ids = want.get("tokens").longArray();
        int[] tokens = Arrays.stream(ids).mapToInt(i -> (int) i).toArray();
        long[] argmax = want.get("argmax").longArray();

        int ranks = ranks();
        if (ranks == 0) {
            Device[] devices = new Device[(int) smile.deep.CUDA.deviceCount()];
            for (int i = 0; i < devices.length; i++) {
                devices[i] = Device.CUDA((byte) i);
            }
            run(() -> new Mistral5Model(dir, layers, devices), want, tokens, argmax, tolerance, true, null);
            return;
        }
        byte[] devices = new byte[ranks];
        for (int i = 0; i < ranks; i++) {
            devices[i] = (byte) i;
        }
        try (TensorParallelGroup group = new TensorParallelGroup(ParallelConfig.tensorParallel(devices))) {
            ExecutorService pool = Executors.newFixedThreadPool(ranks);
            CyclicBarrier barrier = ranks > 1 ? new CyclicBarrier(ranks) : null;
            try {
                List<Future<?>> futures = new ArrayList<>();
                for (int r = 0; r < ranks; r++) {
                    int rank = r;
                    futures.add(pool.submit(() -> {
                        run(() -> new Mistral5Model(dir, layers, group, rank), want, tokens, argmax, tolerance, rank == 0,
                                barrier);
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get();
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /** Decodes {@code tokens[from, from + count)} on a graph and eagerly after the same prefill. */
    private static void compareGraph(Mistral5Model model, int[] tokens, int from, int count, CyclicBarrier barrier,
                                     StringBuilder report, String name) throws Exception {
        int[] prompt = Arrays.copyOfRange(tokens, 0, from);
        try (Mistral5Model.Session graphed = model.newSession();
             Mistral5Model.Session eager = model.newSession();
             Mistral5Model.Session twin = model.newSession()) {
            model.forward(prompt, twin, null).close();
            model.forward(prompt, graphed, null).close();
            model.forward(prompt, eager, null).close();
            double worst = 0;
            int agree = 0;
            long graphTime = 0;
            long eagerTime = 0;
            long captureTime = 0;
            for (int i = 0; i < count; i++) {
                int token = tokens[from + i];
                long start = System.nanoTime();
                model.prepareGraph(graphed, barrier);
                captureTime += System.nanoTime() - start;
                start = System.nanoTime();
                Tensor got = model.replay(token, graphed);
                long replayed = System.nanoTime() - start;
                graphTime += replayed;
                start = System.nanoTime();
                Tensor hidden = model.forward(new int[]{token}, eager, null);
                Tensor want = model.logits(hidden);
                Aten.one("aten::sum", want).doubleValue();
                eagerTime += System.nanoTime() - start;
                // the captured operations run eagerly: the replay must reproduce them exactly
                Device device = got.device();
                Tensor ids = Tensor.of(new long[]{token}, 1).to(device);
                Tensor at = Tensor.of(new long[]{twin.length()}, 1).to(device);
                model.reserve(twin);
                Tensor[] padded = model.step(ids, at, twin);
                model.advance(twin);
                double replayError = rel(got, padded[1]);
                report.append(String.format("    step %d replay vs padded eager %.2e%n", i, replayError));
                assertTrue(replayError < 1e-6, "replay differs from the captured operations: " + replayError);
                padded[0].close();
                padded[1].close();
                ids.close();
                at.close();
                double error = rel(got, want);
                worst = Math.max(worst, error);
                report.append(String.format("    step %d replay %.0f ms, logits %.2e, hidden %.2e%n", i, replayed / 1e6,
                        error, rel(model.replayedHidden(graphed), hidden)));
                agree += Aten.one("aten::argmax", got, -1L).intValue()
                        == Aten.one("aten::argmax", want, -1L).intValue() ? 1 : 0;
                got.close();
                want.close();
                hidden.close();
            }
            report.append(String.format("graph %s: top-1 %d of %d, worst logits relL2 %.2e, %.0f ms/token "
                            + "(eager %.0f), capture %.1f s%n", name, agree, count, worst,
                    graphTime / 1e6 / count, eagerTime / 1e6 / count, captureTime / 1e9));
            assertTrue(worst < 0.05, "graph differs from eager: " + worst);
        }
    }

    /**
     * Decodes three sequences of different lengths one at a time, then as a batch, eagerly and on a graph. The batch
     * changes its order from step to step, and one sequence leaves it half way. The results are close, not equal: the
     * products round differently for another number of rows, and the model amplifies that.
     */
    private static void compareBatch(Mistral5Model model, int[] tokens, CyclicBarrier barrier, StringBuilder report)
            throws Exception {
        int[] lengths = {tokens.length - 16, tokens.length - 40, tokens.length - 24};
        int count = 8;
        Mistral5Model.Session[] alone = new Mistral5Model.Session[3];
        Mistral5Model.Session[] eager = new Mistral5Model.Session[3];
        Mistral5Model.Session[] graphed = new Mistral5Model.Session[3];
        for (int i = 0; i < 3; i++) {
            alone[i] = model.newSession();
            eager[i] = model.newSession();
            graphed[i] = model.newSession();
            int[] prompt = Arrays.copyOfRange(tokens, 0, lengths[i]);
            model.forward(prompt, alone[i], null).close();
            model.forward(prompt, eager[i], null).close();
            model.forward(prompt, graphed[i], null).close();
        }
        Tensor[][] want = new Tensor[count][3];
        for (int step = 0; step < count; step++) {
            for (int i = 0; i < 3; i++) {
                try (Tensor hidden = model.forward(new int[]{tokens[lengths[i] + step]}, alone[i], null)) {
                    want[step][i] = model.logits(hidden);
                }
            }
        }
        double worstEager = 0;
        double worstGraph = 0;
        int agree = 0;
        int total = 0;
        long graphTime = 0;
        for (int step = 0; step < count; step++) {
            int[] order = step >= count / 2 ? new int[]{2, 0} : step % 2 == 0 ? new int[]{0, 1, 2} : new int[]{2, 1, 0};
            int[] next = new int[order.length];
            Mistral5Model.Session[] e = new Mistral5Model.Session[order.length];
            Mistral5Model.Session[] g = new Mistral5Model.Session[order.length];
            for (int r = 0; r < order.length; r++) {
                next[r] = tokens[lengths[order[r]] + step];
                e[r] = eager[order[r]];
                g[r] = graphed[order[r]];
            }
            Tensor batched;
            try (Tensor hidden = model.forward(next, e)) {
                batched = model.logits(hidden);
            }
            model.prepareGraph(g, barrier);
            long start = System.nanoTime();
            Tensor replayed = model.replay(next, g);
            Aten.one("aten::sum", replayed).doubleValue();
            graphTime += System.nanoTime() - start;
            for (int r = 0; r < order.length; r++) {
                Tensor single = want[step][order[r]];
                worstEager = Math.max(worstEager, rel(rows(batched, r, 1), single));
                worstGraph = Math.max(worstGraph, rel(rows(replayed, r, 1), single));
                agree += Aten.one("aten::argmax", rows(replayed, r, 1), -1L).intValue()
                        == Aten.one("aten::argmax", single, -1L).intValue() ? 1 : 0;
                total++;
            }
            batched.close();
            replayed.close();
        }
        report.append(String.format("batch: top-1 %d of %d, worst logits relL2 eager %.2e, graph %.2e, %.0f ms/step%n",
                agree, total, worstEager, worstGraph, graphTime / 1e6 / count));
        for (Tensor[] step : want) {
            for (Tensor t : step) {
                t.close();
            }
        }
        for (int i = 0; i < 3; i++) {
            alone[i].close();
            eager[i].close();
            graphed[i].close();
        }
        assertTrue(worstEager < 0.05 && worstGraph < 0.05, "batched decode differs from single decode");
    }

    /** Runs the dump's tokens through a model; every rank does the same calls, one of them reports. */
    private static void run(Callable<Mistral5Model> load, Map<String, Tensor> want, int[] tokens, long[] argmax,
                            double tolerance, boolean reporting, CyclicBarrier barrier) throws Exception {
        StringBuilder report = new StringBuilder();
        long start = System.nanoTime();
        try (Mistral5Model model = load.call();
             Mistral5Model.Session session = model.newSession()) {
            report.append(String.format("loaded in %.0f s%n", (System.nanoTime() - start) / 1e9));
            int prefill = tokens.length - DECODE;
            int agree = 0;
            double worst = 0;
            int from = 0;
            while (from < tokens.length) {
                int count = from == 0 ? prefill : 1;
                Map<String, Tensor> trace = new HashMap<>();
                start = System.nanoTime();
                Tensor hidden = model.forward(Arrays.copyOfRange(tokens, from, from + count), session, trace);
                report.append(String.format("positions %d..%d: %.1f s%n", from, from + count - 1,
                        (System.nanoTime() - start) / 1e9));
                for (int i = 0; trace.containsKey("block." + i); i++) {
                    double e = rel(trace.get("block." + i), rows(want.get("block." + i), from, count));
                    worst = Math.max(worst, e);
                    report.append(String.format("  block.%d %.2e%n", i, e));
                }
                double h = rel(trace.get("hidden"), rows(want.get("hidden"), from, count));
                worst = Math.max(worst, h);
                Tensor logits = model.logits(hidden);
                long[] got = Aten.one("aten::argmax", logits, -1L).to(Device.CPU()).longArray();
                for (int i = 0; i < count; i++) {
                    agree += got[i] == argmax[from + i] ? 1 : 0;
                }
                report.append(String.format("  hidden %.2e%n", h));
                if (from + count == tokens.length) {
                    double l = rel(rows(logits, count - 1, 1).to(Device.CPU()),
                            want.get("logits_last").reshape(1, -1));
                    report.append(String.format("  last logits %.2e%n", l));
                }
                from += count;
                if (from == prefill && reporting) {
                    report.append("  prefill stages: ").append(Mistral5Model.stageReport()).append('\n');
                } else if (from == tokens.length && reporting) {
                    report.append("  decode stages: ").append(Mistral5Model.stageReport()).append('\n');
                }
            }
            report.append(String.format("top-1 agreement %d of %d, worst relative L2 %.2e%n", agree, tokens.length, worst));
            if ("1".equals(System.getenv("MISTRAL5_GRAPH"))) {
                assertTrue(model.supportsGraph(), "decode graphs are not supported");
                compareGraph(model, tokens, tokens.length - 16, 16, barrier, report, "dump");
                // the closed sessions are handed out again, with their buffers and graph
                compareGraph(model, tokens, tokens.length - 40, 8, barrier, report, "reused");
                // a reused session whose caches grow during the prefill must not replay its old graph
                int[] regrown = new int[4200];
                for (int i = 0; i < regrown.length; i++) {
                    regrown[i] = tokens[i % tokens.length];
                }
                compareGraph(model, regrown, 4190, 6, barrier, report, "regrown");
                // the caches start at 4096 positions: decode across that boundary (on new sessions, as the reused
                // ones have grown)
                model.forgetIdle();
                int[] longer = new int[4100];
                for (int i = 0; i < longer.length; i++) {
                    longer[i] = tokens[i % tokens.length];
                }
                compareGraph(model, longer, 4090, 10, barrier, report, "growth");
                compareBatch(model, tokens, barrier, report);
            }
            if (reporting) {
                System.out.println(report);
                assertTrue(worst < tolerance, "worst relative L2 " + worst);
                // a slice's logits come from a truncated model and are full of near ties: it sits at about 98 %
                double needed = want.containsKey("block." + (FULL_BLOCKS - 1)) ? 0.98 : 0.97;
                assertTrue(agree >= needed * tokens.length, "top-1 agreement " + agree + "/" + tokens.length);
            }
        }
    }
}
