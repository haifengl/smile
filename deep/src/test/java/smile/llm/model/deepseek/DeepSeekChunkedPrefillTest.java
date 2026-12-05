/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package smile.llm.model.deepseek;

import java.util.Random;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Opt-in (real checkpoint, CUDA): a prompt prefilled in chunks (each starting where the previous one ended, including a one-token chunk
 * and chunk boundaries inside a compression group and inside the sliding window) gives the same logits, now and after some decode steps,
 * as the same prompt prefilled in one pass, within the noise between two one-pass prefills. {@code DEEPSEEK_DIR} is the checkpoint,
 * {@code DEEPSEEK_CUDA} the number of GPUs, {@code DEEPSEEK_LAYERS} how many layers to load (3 reaches the first compressed layer,
 * 26 also the ratio-1 layers and the candidate blocks), {@code DEEPSEEK_CHUNK_TOKENS} the prompt length (default 1500).
 * Also runnable as {@code main} (no JUnit needed).
 */
@Tag("cuda")
public class DeepSeekChunkedPrefillTest {
    @Test
    public void testGivenChunkedPrefillThenLogitsMatchOnePassPrefill() throws Exception {
        String dir = System.getenv("DEEPSEEK_DIR");
        int gpus = Integer.parseInt(System.getenv().getOrDefault("DEEPSEEK_CUDA", "0"));
        Assumptions.assumeTrue(dir != null && gpus > 0, "DEEPSEEK_DIR / DEEPSEEK_CUDA not set");
        run(dir, gpus, Integer.parseInt(System.getenv().getOrDefault("DEEPSEEK_LAYERS", "3")),
                Integer.parseInt(System.getenv().getOrDefault("DEEPSEEK_CHUNK_TOKENS", "1500")));
    }

    public static void main(String[] args) throws Exception {
        run(args[0], Integer.parseInt(args[1]), Integer.parseInt(args[2]), Integer.parseInt(args[3]), true);
    }

    private static double relL2(float[] a, float[] b) {
        double num = 0;
        double den = 0;
        for (int i = 0; i < a.length; i++) {
            double d = a[i] - b[i];
            num += d * d;
            den += (double) b[i] * b[i];
        }
        return Math.sqrt(num / den);
    }

    private static int argmax(float[] a) {
        int b = 0;
        for (int i = 1; i < a.length; i++) {
            if (a[i] > a[b]) {
                b = i;
            }
        }
        return b;
    }

    static void run(String dir, int gpus, int layers, int n) throws Exception {
        run(dir, gpus, layers, n, false);
    }

    static void run(String dir, int gpus, int layers, int n, boolean halt) throws Exception {
        byte[] dev = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            dev[i] = (byte) i;
        }
        Random rnd = new Random(7);
        int[] p = new int[n];
        for (int i = 0; i < n; i++) {
            p[i] = 1000 + rnd.nextInt(60000);
        }
        // chunk ends: inside a window, a one-token chunk, an odd boundary, the rest
        String spec = System.getenv().getOrDefault("DEEPSEEK_CHUNK_ENDS", "97,98,333,700,701,1100");
        int[] ends = java.util.stream.IntStream.concat(java.util.Arrays.stream(spec.split(",")).mapToInt(Integer::parseInt).filter(e -> e < n),
                java.util.stream.IntStream.of(n)).toArray();
        int steps = 6;
        try (DeepSeek m = DeepSeek.build(dir, layers, n + 64, dev)) {
            int a1 = m.bind(p, n + steps + 2);
            int a2 = m.bind(p, n + steps + 2);
            int b = m.bind(p, n + steps + 2);
            float[] la1 = Dsv.host(m.prefill(a1, p, 0)).floatArray();
            float[] la2 = Dsv.host(m.prefill(a2, p, 0)).floatArray();
            float[] lb = null;
            int from = 0;
            for (int end : ends) {
                if (end <= from) {
                    continue;
                }
                var l = m.prefillChunk(b, p, from, end);
                if (end == n) {
                    lb = Dsv.host(l).floatArray();
                } else if (l != null) {
                    throw new IllegalStateException("logits before the last chunk");
                }
                from = end;
            }
            double noise = relL2(la2, la1);
            double chunked = relL2(lb, la1);
            System.out.printf("layers=%d n=%d prefill: one-pass vs one-pass relL2 %.4f, chunked vs one-pass %.4f, argmax %d/%d/%d%n",
                    layers, n, noise, chunked, argmax(la1), argmax(la2), argmax(lb));
            check(chunked < Math.max(0.05, 3 * noise), "chunked prefill logits differ: relL2 " + chunked + " (noise " + noise + ")");
            int[] ids = {a1, a2, b};
            int[] last = {argmax(la1), argmax(la1), argmax(la1)};
            for (int s = 0; s < steps; s++) {
                int[] pos = {n + s, n + s, n + s};
                float[] l = Dsv.host(m.decodeStep(ids, last, pos)).floatArray();
                int v = l.length / 3;
                float[] x1 = java.util.Arrays.copyOfRange(l, 0, v);
                float[] x2 = java.util.Arrays.copyOfRange(l, v, 2 * v);
                float[] x3 = java.util.Arrays.copyOfRange(l, 2 * v, 3 * v);
                double dn = relL2(x2, x1);
                double dc = relL2(x3, x1);
                System.out.printf("  decode %d: noise %.4f chunked %.4f%n", s, dn, dc);
                check(dc < Math.max(0.05, 3 * dn), "decode step " + s + " after chunked prefill differs: relL2 " + dc + " (noise " + dn + ")");
                int t = argmax(x1);
                last = new int[]{t, t, t};
            }
            if (halt) {
                System.out.flush();
                Runtime.getRuntime().halt(0);        // closing the NCCL communicators can hang after a test
            }
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
