package smile.llm.model.deepseek;

import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;
import smile.torch.Aten;

/** Micro-benchmark of the per-layer top-k of the indexer at decode: {@code main(cudaDevice)}. */
public class DeepSeekTopkBench {
    public static void main(String[] args) throws Exception {
        try {
            Device dev = Device.CUDA((byte) Integer.parseInt(args[0]));
            Dsv.setDevice(dev);
            for (int rows : new int[]{1, 4}) {
                for (int t : new int[]{1000, 10_000, 60_000, 120_000, 240_000}) {
                    Tensor score = Dsv.o("aten::rand", new long[]{rows, t}).to(dev);
                    for (int i = 0; i < 5; i++) {
                        Aten.call("aten::topk", score, 512L, -1L, true, false);
                    }
                    Dsv.host(score);
                    int reps = 50;
                    long t0 = System.nanoTime();
                    Tensor last = null;
                    for (int i = 0; i < reps; i++) {
                        Tensor top = Aten.call("aten::topk", score, 512L, -1L, true, false)[1];
                        last = top;
                    }
                    Dsv.host(last);
                    double topk = (System.nanoTime() - t0) / 1e3 / reps;
                    Tensor top = Aten.call("aten::topk", score, 512L, -1L, true, false)[1];
                    t0 = System.nanoTime();
                    for (int i = 0; i < reps; i++) {
                        last = Aten.call("aten::sort", top, -1L, false)[0];
                    }
                    Dsv.host(last);
                    double sort = (System.nanoTime() - t0) / 1e3 / reps;
                    Tensor mask = Dsv.o("aten::gt.Scalar", score, 0.5);
                    t0 = System.nanoTime();
                    for (int i = 0; i < reps; i++) {
                        last = Dsv.o("aten::masked_fill.Scalar", score, mask, Double.NEGATIVE_INFINITY);
                    }
                    Dsv.host(last);
                    double fill = (System.nanoTime() - t0) / 1e3 / reps;
                    System.out.printf("BENCH rows=%d keys=%d: topk(512) %.0f us, sort %.0f us, masked_fill %.0f us%n", rows, t, topk, sort, fill);
                }
            }
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}
