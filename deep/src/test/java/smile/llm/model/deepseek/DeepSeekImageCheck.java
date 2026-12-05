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

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import smile.llm.ContentPart;
import smile.llm.ImageUrlPart;
import smile.llm.Message;
import smile.llm.TextPart;
import smile.llm.template.DeepSeekChatTemplate;

/**
 * Checks the image preprocessing and prompt expansion against the reference ({@code image_ref.py}):
 * {@code main(checkpointDir, dataDir)}; no GPU is used.
 */
public class DeepSeekImageCheck {
    private static float[] floats(Path p) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(p)).order(ByteOrder.LITTLE_ENDIAN);
        float[] f = new float[b.remaining() / 4];
        b.asFloatBuffer().get(f);
        return f;
    }

    private static int[] ints(Path p) throws Exception {
        return Arrays.stream(Files.readString(p).trim().split("\\s+")).mapToInt(Integer::parseInt).toArray();
    }

    private static DeepSeekImageProcessor.Patches patches(DeepSeekImageProcessor proc, Path data, String name, String ext) throws Exception {
        String file = name.equals("carrots") || name.equals("corn") ? "/nfs/models/DeepSeek-V4.1-Flash/inference/examples/images/" + name + ".jpeg"
                : data + "/" + name + ".png";
        return proc.process(smile.llm.model.minimax.MiniMaxMedia.image(file));
    }

    public static void main(String[] args) throws Exception {
        try {
            Path dir = Path.of(args[0]), data = Path.of(args[1]);
            DeepSeekVisionArgs va = DeepSeekVisionArgs.load(dir.resolve("config.json").toFile());
            DeepSeekImageProcessor proc = new DeepSeekImageProcessor(va);
            for (String name : new String[]{"carrots", "corn", "tiny", "small_rgba", "wide", "tall", "big", "odd"}) {
                int[] meta = ints(data.resolve(name).resolve("meta.txt"));
                float[] ref = floats(data.resolve(name).resolve("patches.bin"));
                var p = patches(proc, data, name, "");
                boolean grid = p.nVitH() == meta[0] && p.nVitW() == meta[1] && p.nLlmH() == meta[2] && p.nLlmW() == meta[3];
                int diff = 0;
                double max = 0;
                if (p.patches().length == ref.length) {
                    for (int i = 0; i < ref.length; i++) {
                        double e = Math.abs(p.patches()[i] - ref[i]);
                        if (e > 0) {
                            diff++;
                        }
                        max = Math.max(max, e);
                    }
                }
                System.out.printf("%-10s grid %s (%dx%d -> %dx%d) values differing %d of %d, max |diff| %.4f%n", name,
                        grid ? "ok" : "MISMATCH " + Arrays.toString(meta), p.nVitH(), p.nVitW(), p.nLlmH(), p.nLlmW(),
                        diff, ref.length, max);
            }
            DeepSeekTokenizer tok = DeepSeekTokenizer.of(args[0]);
            DeepSeekChatTemplate template = new DeepSeekChatTemplate();
            String odd = data + "/odd.png", tiny = data + "/tiny.png", rgba = data + "/small_rgba.png";
            check("dialog1", data, tok, template, proc, va, new Message[]{
                    user(new TextPart("What is this?"), new ImageUrlPart(odd))});
            check("dialog2", data, tok, template, proc, va, new Message[]{
                    Message.system("Be brief."),
                    user(new ImageUrlPart(tiny), new TextPart("and"), new ImageUrlPart(rgba), new TextPart("differ how?"))});
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }

    private static Message user(ContentPart... parts) {
        return new Message(smile.llm.Role.user, List.of(parts));
    }

    private static void check(String name, Path data, DeepSeekTokenizer tok, DeepSeekChatTemplate template,
                              DeepSeekImageProcessor proc, DeepSeekVisionArgs va, Message[] dialog) throws Exception {
        int[] ids = tok.encodeWithSpecials(template.encode(Arrays.asList(dialog), null));
        List<DeepSeekImageProcessor.Patches> ps = new ArrayList<>();
        for (Message m : dialog) {
            for (ContentPart part : m.parts()) {
                if (part instanceof ImageUrlPart i) {
                    ps.add(proc.process(smile.llm.model.minimax.MiniMaxMedia.image(i.url())));
                }
            }
        }
        DeepSeekMultimodal mm = DeepSeekMultimodal.expand(ids, va.imageTokenId(), ps, 1 << 20);
        int[] tokens = ints(data.resolve(name).resolve("tokens.txt"));
        int[] types = ints(data.resolve(name).resolve("types.txt"));
        boolean t = Arrays.equals(tokens, mm.inputIds());
        boolean y = types.length == mm.tokenTypes().length;
        for (int i = 0; y && i < types.length; i++) {
            y = types[i] == mm.tokenTypes()[i];
        }
        System.out.printf("%s: ids %s (%d vs %d), types %s%n", name, t ? "equal" : "DIFFER", mm.inputIds().length,
                tokens.length, y ? "equal" : "DIFFER");
    }
}
