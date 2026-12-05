/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * Smile is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Smile is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Smile.  If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.deepseek;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.imageio.ImageIO;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.TextPart;

/**
 * End-to-end image check of the full model: {@code main(checkpoint, gpus, maxNewTokens)} asks questions about generated
 * and example images, greedily, through the multimodal prefill path (and repeats one to exercise prefix reuse).
 */
public class DeepSeekVisionE2E {
    private static int argmax(float[] a) {
        int b = 0;
        for (int i = 1; i < a.length; i++) {
            if (a[i] > a[b]) {
                b = i;
            }
        }
        return b;
    }

    private static String shape(String name, int w, int h, java.util.function.Consumer<Graphics2D> paint) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING, java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        paint.accept(g);
        g.dispose();
        File f = File.createTempFile(name, ".png");
        ImageIO.write(img, "png", f);
        return f.getPath();
    }

    public static void main(String[] args) throws Exception {
        int gpus = Integer.parseInt(args[1]);
        int maxNew = Integer.parseInt(args[2]);
        byte[] dev = new byte[gpus];
        for (int i = 0; i < gpus; i++) {
            dev[i] = (byte) i;
        }
        try (DeepSeek m = DeepSeek.build(args[0], 0, 8192, dev)) {
            m.setPrefixReuseEnabled(true);
            DeepSeekTokenizer tok = DeepSeekTokenizer.of(args[0]);
            int eos = tok.encodeWithSpecials(smile.llm.template.DeepSeekChatTemplate.EOS)[0];
            String red = shape("circle", 448, 448, g -> {
                g.setColor(new Color(220, 20, 30));
                g.fillOval(100, 100, 250, 250);
            });
            String text = args.length > 3 ? args[3] : red;       // rendered outside (the container has no fonts)
            String two = shape("two", 640, 320, g -> {
                g.setColor(new Color(20, 60, 220));
                g.fillRect(40, 60, 240, 200);
                g.setColor(new Color(20, 160, 40));
                g.fillOval(340, 60, 240, 200);
            });
            String ex = "/nfs/models/DeepSeek-V4.1-Flash/inference/examples/images/";
            String[][] cases = {
                    {red, "What color is the circle in this image? Answer in one word."},
                    {text, "What text is written in this image?"},
                    {two, "Describe the shapes and their colors."},
                    {ex + "carrots.jpeg", "Describe this image briefly."},
                    {ex + "corn.jpeg", "What vegetable is this?"},
                    {red, "What color is the circle in this image? Answer in one word."}};
            for (String[] c : cases) {
                DeepSeekMultimodal mm = m.processMultimodal(new Message[]{Message.user(new ImageUrlPart(c[0]), new TextPart(c[1]))},
                        (ChatOptions) null);
                int n = mm.inputIds().length;
                int id = m.bind(mm.cacheKey(), n + maxNew + 2);
                int matched = m.prefixLen(id);
                m.warmPrefix(id, mm.cacheKey(), matched);
                long t0 = System.nanoTime();
                Tensor logits = m.prefillMultimodal(id, mm, matched, n);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                int t = argmax(Dsv.host(logits).floatArray());
                List<Integer> out = new ArrayList<>();
                for (int s = 0; s < maxNew && t != eos; s++) {
                    out.add(t);
                    float[] l = Dsv.host(m.decodeStep(new int[]{id}, new int[]{t}, new int[]{n + s})).floatArray();
                    t = argmax(l);
                }
                System.out.println("E2E [" + new File(c[0]).getName() + "] " + c[1] + "\n    prompt " + n + " tokens, resumed at "
                        + matched + ", prefill " + ms + " ms\n    -> " + m.decode(out.stream().mapToInt(Integer::intValue).toArray()).replace("\n", " "));
                m.evict(id);
            }
            System.out.println("E2E " + m.prefixCacheStats());
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }
}
