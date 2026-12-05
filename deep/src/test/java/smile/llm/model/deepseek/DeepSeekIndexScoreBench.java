package smile.llm.model.deepseek;

import java.util.Arrays;
import java.util.Random;
import smile.deep.tensor.Device;
import smile.deep.tensor.ScalarType;
import smile.deep.tensor.Tensor;

/**
 * Times the indexer's score kernel at decode and prints a hash of its output, so runs with and without
 * {@code SMILE_DS_INDEX_REFERENCE=1} can be compared bit for bit: {@code main(cudaDevice)}.
 */
public class DeepSeekIndexScoreBench {
    private static Tensor bf16(Random r, long... shape) {
        long n = 1;
        for (long s : shape) {
            n *= s;
        }
        float[] f = new float[(int) n];
        for (int i = 0; i < f.length; i++) {
            f[i] = (float) r.nextGaussian();
        }
        return Tensor.of(f, shape).to(ScalarType.BFloat16);
    }

    public static void main(String[] args) throws Exception {
        try {
            Device dev = Device.CUDA((byte) Integer.parseInt(args[0]));
            Dsv.setDevice(dev);
            Random r = new Random(5);
            for (int rows : new int[]{1, 4, 6, 8}) {
                for (int t : new int[]{1000, 60_000, 120_000, 250_000}) {
                    Tensor q = bf16(r, 1, rows, 32, 128).to(dev);
                    Tensor k = bf16(r, 1, t, 128).to(dev);
                    Tensor w = bf16(r, 1, rows, 32).to(dev);
                    Tensor s = smile.torch.Native.dsIndexScore(q, k, w);
                    Dsv.host(s);
                    int reps = 20;
                    long t0 = System.nanoTime();
                    for (int i = 0; i < reps; i++) {
                        s = smile.torch.Native.dsIndexScore(q, k, w);
                    }
                    Dsv.host(s);
                    double us = (System.nanoTime() - t0) / 1e3 / reps;
                    float[] out = Dsv.host(s).to(ScalarType.Float).floatArray();
                    Tensor want = Dsv.o("aten::sum.dim_IntList", Dsv.o("aten::mul.Tensor",
                            Dsv.o("aten::relu", Dsv.o("aten::einsum", "bshd,btd->bsht", new Tensor[]{q, k})), w.unsqueeze(-1)),
                            new long[]{2});
                    float[] ref = Dsv.host(want).to(ScalarType.Float).floatArray();
                    double num = 0, den = 0;
                    for (int i = 0; i < out.length; i++) {
                        double d = out[i] - ref[i];
                        num += d * d;
                        den += (double) ref[i] * ref[i];
                    }
                    // overlap of the 512 best keys of each row
                    Tensor a = smile.torch.Aten.call("aten::topk", s.reshape(rows, t), 512L, -1L, true, false)[1];
                    Tensor b = smile.torch.Aten.call("aten::topk", want.reshape(rows, t), 512L, -1L, true, false)[1];
                    long[] ia = Dsv.host(a).longArray(), ib = Dsv.host(b).longArray();
                    int common = 0;
                    for (int r2 = 0; r2 < rows; r2++) {
                        java.util.Set<Long> set = new java.util.HashSet<>();
                        for (int i = 0; i < 512; i++) {
                            set.add(ib[r2 * 512 + i]);
                        }
                        for (int i = 0; i < 512; i++) {
                            if (set.contains(ia[r2 * 512 + i])) {
                                common++;
                            }
                        }
                    }
                    System.out.printf("SCORE rows=%d keys=%d: %.0f us per call, relL2 vs composed ops %.2e, top-512 overlap %.4f, hash %d%n",
                            rows, t, us, Math.sqrt(num / den), common / (512.0 * rows), Arrays.hashCode(out));
                }
            }
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}
