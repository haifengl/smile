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
            for (int rows : new int[]{1, 4}) {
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
                    System.out.printf("SCORE rows=%d keys=%d: %.0f us per call, hash %d%n", rows, t, us, Arrays.hashCode(out));
                }
            }
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}
