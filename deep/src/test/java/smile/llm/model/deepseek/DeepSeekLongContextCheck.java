/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version.
 */
package smile.llm.model.deepseek;

import smile.llm.Message;

/**
 * Manual driver (real checkpoint, CUDA): needle-in-a-haystack prompts of increasing length through {@link DeepSeek#generate}, which
 * prefills them in chunks. Arguments: checkpoint dir, GPUs, layers, max sequence length, then the prompt lengths in tokens.
 */
public class DeepSeekLongContextCheck {
    public static void main(String[] args) throws Exception {
        int gpus = Integer.parseInt(args[1]);
        byte[] dev = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            dev[i] = (byte) i;
        }
        String filler = "The sky was grey and the market was quiet that morning. ";
        try (DeepSeek m = DeepSeek.build(args[0], Integer.parseInt(args[2]), Integer.parseInt(args[3]), dev)) {
            int perFiller = m.encodeChat(Message.user(filler.repeat(100))).length / 100 + 1;
            for (int i = 4; i < args.length; i++) {
                int target = Integer.parseInt(args[i]);
                int reps = Math.max(2, target / Math.max(1, perFiller - 1));
                String half = filler.repeat(reps / 2);
                String text = half + "The secret code is PINEAPPLE-42. " + half + "\nWhat is the secret code? Answer briefly.";
                int[] prompt = m.encodeChat(Message.user(text));
                long t = System.nanoTime();
                smile.llm.ChatCompletion c;
                try {
                    c = m.generate(prompt, 24, 0.0, 1.0, false, 1L, null, null);
                } catch (Throwable e) {
                    System.out.println("LONGCTX tokens=" + prompt.length + " FAILED " + e);
                    for (Throwable x = e; x != null; x = x.getCause()) {
                        System.out.println("LONGCTX   cause: " + x);
                    }
                    System.out.flush();
                    Runtime.getRuntime().halt(1);
                    return;
                }
                String answer = c.content() == null ? "" : c.content();
                System.out.printf("LONGCTX tokens=%d time=%.1fs found=%b answer=%s%n", prompt.length,
                        (System.nanoTime() - t) / 1e9, answer.contains("PINEAPPLE-42"), answer.replace('\n', ' '));
                System.out.flush();
            }
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }
}
