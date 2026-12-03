/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.llm.model.inkling;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import smile.deep.tensor.Device;
import smile.deep.tensor.Tensor;
import smile.llm.ChatOptions;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.Role;
import smile.llm.TextPart;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Prefix reuse for image prompts on the sharded model: a conversation about an image is prefilled and finished (its snapshots
 * are stored under the images' content key), another question about the same image resumes from the stored prefix and
 * agrees with a cold prefill, and a different image never matches a prefix that includes the first one.
 *
 * <p>Opt-in, GPU: {@code INKLING_CKPT}, {@code INKLING_TP} (device ids), {@code INKLING_VISION} (the directory of
 * {@link InklingVisionTest}: {@code ref.json} and the PNGs, at least two images), {@code INKLING_LAYERS}.
 *
 * @author Haifeng Li
 */
public class InklingTpImageReuseTest {
    private static double tv(float[] a, float[] b) {
        double ma = Double.NEGATIVE_INFINITY, mb = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < a.length; i++) {
            ma = Math.max(ma, a[i]);
            mb = Math.max(mb, b[i]);
        }
        double sa = 0, sb = 0;
        for (int i = 0; i < a.length; i++) {
            sa += Math.exp(a[i] - ma);
            sb += Math.exp(b[i] - mb);
        }
        double tv = 0;
        for (int i = 0; i < a.length; i++) {
            tv += Math.abs(Math.exp(a[i] - ma) / sa - Math.exp(b[i] - mb) / sb);
        }
        return tv / 2;
    }

    /** A long system-like text first, so the image ends well past the first snapshot position (1024). */
    private static Message[] dialog(File image, String question) {
        String filler = "The following notes are background for the question that comes after the picture. ".repeat(80);
        return new Message[]{new Message(Role.user, List.of(new TextPart(filler), new ImageUrlPart(image.toURI().toString()),
                new TextPart(question)))};
    }

    private static int firstImageToken(int[] ids, int imageToken) {
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == imageToken) {
                return i;
            }
        }
        return -1;
    }

    /** Binds by the cache key as the engine does, resumes from the stored prefix and returns the logits and the match. */
    private static Object[] prefill(InklingTp model, InklingMultimodal mm) {
        int n = mm.inputIds().length;
        int id = model.bind(mm.cacheKey(), n + 64);
        int matched = model.prefixLen(id);
        int from = matched > 0 ? Math.min(matched, n - 1) : 0;
        if (from > 0) {
            model.warmPrefix(id, mm.cacheKey(), from);
        }
        Tensor logits = model.prefillMultimodal(id, mm, from, n);
        return new Object[]{id, matched, logits};
    }

    @Test
    public void testGivenFinishedImageConversationThenQuestionsAboutTheSameImageResumeAndOtherImagesDoNot() throws Exception {
        String ckpt = System.getenv("INKLING_CKPT");
        String tp = System.getenv("INKLING_TP");
        String dir = System.getenv("INKLING_VISION");
        Assumptions.assumeTrue(ckpt != null && tp != null && dir != null && new File(dir, "ref.json").exists(),
                "set INKLING_CKPT, INKLING_TP and INKLING_VISION");
        JsonNode refs = new ObjectMapper().readTree(new File(dir, "ref.json"));
        Assumptions.assumeTrue(refs.size() >= 2, "needs two images");
        File imageA = new File(dir, refs.get(0).get("name").asString() + ".png");
        File imageB = new File(dir, refs.get(1).get("name").asString() + ".png");
        String[] ids = tp.split(",");
        byte[] devices = new byte[ids.length];
        for (int i = 0; i < devices.length; i++) {
            devices[i] = Byte.parseByte(ids[i].trim());
        }
        int layers = Integer.parseInt(System.getenv().getOrDefault("INKLING_LAYERS", "0"));
        InklingTp model = InklingTp.build(ckpt, layers, 16384, devices);
        InklingMultimodal first = null, second = null, other = null, coldSecond = null;
        try {
            first = model.processMultimodal(dialog(imageA, "What is in the picture?"), ChatOptions.NONE);
            second = model.processMultimodal(dialog(imageA, "What colors does it use?"), ChatOptions.NONE);
            other = model.processMultimodal(dialog(imageB, "What is in the picture?"), ChatOptions.NONE);
            int imageToken = InklingVisionArgs.load(ckpt).imageToken();
            int firstImage = firstImageToken(first.inputIds(), imageToken);
            assertTrue(firstImage > 1024, "the test image must start after the first snapshot position, at " + firstImage);
            assertFalse(Arrays.equals(first.cacheKey(), other.cacheKey()), "different images must have different keys");

            // cold reference for the second question, no reuse
            model.setPrefixReuseEnabled(false);
            Object[] cold = prefill(model, second);
            assertEquals(0, (int) cold[1]);
            float[] coldLogits = ((Tensor) cold[2]).to(Device.CPU()).floatArray();
            ((Tensor) cold[2]).close();
            model.evict((int) cold[0]);

            // the first conversation stores its snapshots (after the image, and at the end)
            model.setPrefixReuseEnabled(true);
            Object[] a = prefill(model, first);
            ((Tensor) a[2]).close();
            model.finish((int) a[0], first.inputIds());
            System.out.println(model.prefixCacheStats());

            // the same image, another question: resumes after the image and agrees with the cold prefill
            long t0 = System.nanoTime();
            Object[] warm = prefill(model, second);
            double secs = (System.nanoTime() - t0) / 1e9;
            int matched = (int) warm[1];
            float[] warmLogits = ((Tensor) warm[2]).to(Device.CPU()).floatArray();
            ((Tensor) warm[2]).close();
            model.evict((int) warm[0]);
            System.out.printf("same image: matched %d of %d tokens (image at %d), %.2f s, TV %.4f%n", matched,
                    second.inputIds().length, firstImage, secs, tv(coldLogits, warmLogits));
            assertTrue(matched > firstImage, "the prefix after the image was not reused (matched " + matched + ")");
            assertTrue(tv(coldLogits, warmLogits) < 0.1, "warm logits diverge from cold");

            // another image: only the text before it can match
            Object[] b = prefill(model, other);
            int matchedOther = (int) b[1];
            ((Tensor) b[2]).close();
            model.evict((int) b[0]);
            System.out.printf("other image: matched %d tokens (image at %d)%n", matchedOther, firstImage);
            assertTrue(matchedOther <= firstImage, "a prefix including a different image matched: " + matchedOther);
        } finally {
            for (InklingMultimodal m : new InklingMultimodal[]{first, second, other, coldSecond}) {
                if (m != null) {
                    m.close();
                }
            }
            model.close();
        }
    }
}
