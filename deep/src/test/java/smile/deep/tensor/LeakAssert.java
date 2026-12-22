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
package smile.deep.tensor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import smile.deep.CUDA;

/**
 * Asserts that running a closure repeatedly does not accumulate native memory.
 *
 * <ul>
 *   <li>CUDA (when available): the caching allocator's live bytes on device 0 are read without forcing a GC, so a
 *       tensor that is not closed counts as a leak.</li>
 *   <li>Host: resident set size is read after a forced GC (uncollected Java garbage otherwise dominates), so only
 *       memory that stays reachable or is never freed is detected. It is coarse: {@code iterations} leaks must
 *       exceed {@link #HOST_SLACK_KB}, and small ones can reuse memory that the allocator already holds, so a
 *       passing check does not rule them out.</li>
 * </ul>
 *
 * There is no count of live native handles to check.
 *
 * @author Haifeng Li
 */
public final class LeakAssert {
    /** Tolerated host RSS growth in KB. */
    public static final long HOST_SLACK_KB = 32 * 1024;
    /** Tolerated growth of CUDA allocator live bytes. */
    private static final long CUDA_SLACK_BYTES = 64 * 1024;

    private LeakAssert() {
    }

    /**
     * Runs the closure and fails if memory grows with it.
     *
     * @param iterations the number of measured runs (a tenth as many warm-up runs precede them).
     * @param body       the closure, which should release everything that it allocates.
     */
    public static void assertNoLeak(int iterations, Runnable body) {
        for (int i = 0; i < Math.max(1, iterations / 10); i++) body.run();
        boolean cuda = CUDA.isAvailable();
        long device = cuda ? CUDA.allocatorStats(0)[0] : 0;
        settle();
        long host = rssKb();
        for (int i = 0; i < iterations; i++) body.run();
        long deviceGrowth = cuda ? CUDA.allocatorStats(0)[0] - device : 0;
        settle();
        long hostGrowth = rssKb() - host;

        if (deviceGrowth > CUDA_SLACK_BYTES) {
            throw new AssertionError("CUDA live bytes grew by " + deviceGrowth + " over " + iterations + " runs");
        }
        if (hostGrowth > HOST_SLACK_KB) {
            throw new AssertionError("RSS grew by " + hostGrowth + " KB over " + iterations + " runs");
        }
    }

    private static void settle() {
        System.gc();
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long rssKb() {
        try {
            Path status = Path.of("/proc/self/status");   // Linux; containers often have no ps
            // RssAnon, not VmRSS: it leaves out the Java heap, which ZGC maps as shared memory and may release
            // while we measure, hiding native growth.
            if (Files.exists(status)) {
                for (String line : Files.readAllLines(status)) {
                    if (line.startsWith("RssAnon:")) return Long.parseLong(line.replaceAll("\\D", ""));
                }
            }
            Process p = new ProcessBuilder("ps", "-o", "rss=", "-p", Long.toString(ProcessHandle.current().pid())).start();
            return Long.parseLong(new String(p.getInputStream().readAllBytes()).trim());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
