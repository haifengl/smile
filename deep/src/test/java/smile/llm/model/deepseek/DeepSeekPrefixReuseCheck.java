/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package smile.llm.model.deepseek;

import java.util.Arrays;
import java.util.Random;

/**
 * Manual driver / opt-in test (real checkpoint, CUDA): a prompt that resumes from a stored prefix snapshot gives the same logits, and
 * decodes the same, as the same prompt prefilled cold in the same chunks. Arguments: checkpoint dir, GPUs, layers, prompt tokens.
 */
public class DeepSeekPrefixReuseCheck {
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

    public static void main(String[] args) throws Exception {
        int gpus = Integer.parseInt(args[1]);
        int layers = Integer.parseInt(args[2]);
        int n = Integer.parseInt(args[3]);
        byte[] dev = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            dev[i] = (byte) i;
        }
        Random rnd = new Random(11);
        int[] p = new int[n];
        for (int i = 0; i < n; i++) {
            p[i] = 1000 + rnd.nextInt(60000);
        }
        // a prompt that shares the first 2600 tokens, then differs
        int[] q = Arrays.copyOf(p, n);
        for (int i = 2600; i < n; i++) {
            q[i] = 1000 + rnd.nextInt(60000);
        }
        int steps = 4;
        try (DeepSeek m = DeepSeek.build(args[0], layers, n + 64, dev)) {
            m.setPrefixReuseEnabled(true);
            int a = m.bind(p, n + steps + 2);
            float[] la = Dsv.host(m.prefill(a, p, m.prefixLen(a))).floatArray();
            System.out.println("REUSE first: prefixLen=" + m.prefixLen(a) + " " + m.prefixCacheStats());
            // the noise floor: the same prompt prefilled cold a second and a third time (the full model is not deterministic run to run)
            m.setPrefixReuseEnabled(false);
            int d1 = m.bind(p, n + steps + 2);
            float[] la2 = Dsv.host(m.prefill(d1, p, 0)).floatArray();
            int d2 = m.bind(p, n + steps + 2);
            float[] la3 = Dsv.host(m.prefill(d2, p, 0)).floatArray();
            System.out.println("REUSE noise floor: cold vs cold relL2 " + relL2(la2, la) + " and " + relL2(la3, la) + " and " + relL2(la3, la2)
                    + ", argmax " + argmax(la) + "/" + argmax(la2) + "/" + argmax(la3));
            m.evict(d1);
            m.evict(d2);
            m.setPrefixReuseEnabled(true);
            // the same prompt again: resumes from the snapshot at 2048 (the last prompt token is always processed)
            int b = m.bind(p, n + steps + 2);
            int matched = m.prefixLen(b);
            m.warmPrefix(b, p, matched);
            float[] lb = Dsv.host(m.prefillChunk(b, p, matched, n)).floatArray();
            System.out.println("REUSE same prompt: resumed at " + matched + " relL2 vs cold " + relL2(lb, la) + " argmax " + argmax(la) + "/" + argmax(lb));
            // a prompt with a shared prefix of 2600 tokens: resumes at 2048, differs afterwards
            m.setPrefixReuseEnabled(false);
            int cOff = m.bind(q, n + steps + 2);
            float[] lcCold = Dsv.host(m.prefill(cOff, q, 0)).floatArray();
            m.setPrefixReuseEnabled(true);
            int c = m.bind(q, n + steps + 2);
            int mq = m.prefixLen(c);
            m.warmPrefix(c, q, mq);
            float[] lc = Dsv.host(m.prefillChunk(c, q, mq, n)).floatArray();
            System.out.println("REUSE shared 2600: resumed at " + mq + " relL2 vs cold " + relL2(lc, lcCold) + " argmax " + argmax(lcCold) + "/" + argmax(lc));
            System.out.println("REUSE " + m.prefixCacheStats());
            // decode a few steps from the cold and the resumed copies of p
            int[] ids = {a, b};
            int[] last = {argmax(la), argmax(la)};
            double worst = 0;
            for (int s = 0; s < steps; s++) {
                float[] l = Dsv.host(m.decodeStep(ids, last, new int[]{n + s, n + s})).floatArray();
                int v = l.length / 2;
                double d = relL2(Arrays.copyOfRange(l, v, 2 * v), Arrays.copyOfRange(l, 0, v));
                worst = Math.max(worst, d);
                int t = argmax(Arrays.copyOfRange(l, 0, v));
                last = new int[]{t, t};
            }
            System.out.println("REUSE decode worst relL2 resumed vs cold " + worst);
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }
}
