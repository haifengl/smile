package smile.llm.model.minimax;

import java.nio.file.Files;
import java.nio.file.Path;
import smile.llm.Message;

/** Diagnostic driver: prefills a real text file in chunks of 2048 and prints how unevenly the experts load the ranks. */
public class MiniMaxEpStats {
    public static void main(String[] args) throws Exception {
        try {
            byte[] devices = new byte[8];
            for (int i = 0; i < 8; i++) {
                devices[i] = (byte) i;
            }
            String text = Files.readString(Path.of(args[1]));
            try (MiniMax m = MiniMax.build(args[0], 2, 50000, devices, 0.85, 16, null, null, false)) {
                int[] p = m.encodeChat(Message.user(text));
                int n = Math.min(p.length, 40000);
                int id = m.bind(java.util.Arrays.copyOf(p, n), n + 16);
                long t0 = System.nanoTime();
                for (int at = 0; at < n; at += 2048) {
                    var l = m.prefillChunk(id, p, at, Math.min(n, at + 2048));
                    if (l != null) {
                        l.close();
                    }
                }
                System.out.println("EPSTATS prefilled " + n + " tokens in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
                System.out.println("EPSTATS " + MiniMaxMoE.rankLoadSummary().replace("\n", " | "));
            }
        } catch (Throwable t) {
            t.printStackTrace(System.out);
        }
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}
