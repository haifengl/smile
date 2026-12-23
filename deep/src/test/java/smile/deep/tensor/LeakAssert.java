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
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import smile.deep.CUDA;
import smile.util.OS;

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

    private static final Pattern FOOTPRINT = Pattern.compile("Footprint: (\\d+) B");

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

    /** Collects until the RSS stops falling, so that garbage of earlier work is not released during a measurement. */
    private static void settle() {
        long previous = Long.MAX_VALUE;
        for (int i = 0; i < 20; i++) {
            System.gc();
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            long now = rssKb();
            if (now > previous - 1024) return;
            previous = now;
        }
    }

    private static String output(String... command) throws IOException {
        Process p = new ProcessBuilder(command).start();
        return new String(p.getInputStream().readAllBytes());
    }

    /** The linker for the Windows working-set query. */
    private static final Linker LINKER = Linker.nativeLinker();
    /** PROCESS_QUERY_LIMITED_INFORMATION, sufficient for GetProcessMemoryInfo. */
    private static final int PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;
    /** Size of PROCESS_MEMORY_COUNTERS through its last field, PeakPagefileUsage (64-bit JVM). */
    private static final int PROCESS_MEMORY_COUNTERS_SIZE = 72;
    /** Offset of PROCESS_MEMORY_COUNTERS.WorkingSetSize: after the cb and PageFaultCount DWORDs and PeakWorkingSetSize. */
    private static final long WORKING_SET_SIZE_OFFSET = 16;

    /** psapi/kernel32 downcalls, bound only on Windows (the libraries do not exist elsewhere). */
    private static final class Windows {
        private static final SymbolLookup KERNEL32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
        private static final SymbolLookup PSAPI = SymbolLookup.libraryLookup("psapi", Arena.global());
        private static final MethodHandle OPEN_PROCESS = LINKER.downcallHandle(
                KERNEL32.find("OpenProcess").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        private static final MethodHandle GET_PROCESS_MEMORY_INFO = LINKER.downcallHandle(
                PSAPI.find("GetProcessMemoryInfo").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        private static final MethodHandle CLOSE_HANDLE = LINKER.downcallHandle(
                KERNEL32.find("CloseHandle").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

        static long rssKb() {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment handle = (MemorySegment) OPEN_PROCESS.invoke(
                        PROCESS_QUERY_LIMITED_INFORMATION, 0, (int) ProcessHandle.current().pid());
                if (handle.address() == 0) throw new IllegalStateException("OpenProcess failed");
                try {
                    MemorySegment counters = arena.allocate(PROCESS_MEMORY_COUNTERS_SIZE);
                    counters.set(ValueLayout.JAVA_INT, 0, PROCESS_MEMORY_COUNTERS_SIZE);   // cb
                    int ok = (int) GET_PROCESS_MEMORY_INFO.invoke(handle, counters, PROCESS_MEMORY_COUNTERS_SIZE);
                    if (ok == 0) throw new IllegalStateException("GetProcessMemoryInfo failed");
                    return counters.get(ValueLayout.JAVA_LONG, WORKING_SET_SIZE_OFFSET) / 1024;
                } finally {
                    CLOSE_HANDLE.invoke(handle);
                }
            } catch (Throwable e) {
                throw new IllegalStateException("Failed to read the process working set", e);
            }
        }
    }

    /**
     * The resident set size of the current process in KB: RssAnon on Linux, the physical footprint on macOS, and the
     * working set on Windows.
     * @return the resident memory size in KB.
     */
    public static long rssKb() {
        try {
            Path status = Path.of("/proc/self/status");   // Linux; containers often have no ps
            // RssAnon, not VmRSS: it leaves out the Java heap, which ZGC maps as shared memory and may release
            // while we measure, hiding native growth.
            if (Files.exists(status)) {
                for (String line : Files.readAllLines(status)) {
                    if (line.startsWith("RssAnon:")) return Long.parseLong(line.replaceAll("\\D", ""));
                }
            }
            String pid = Long.toString(ProcessHandle.current().pid());
            // macOS: the physical footprint rather than the RSS, which falls as the system compresses and swaps out
            // memory that the process still holds.
            if (Files.isExecutable(Path.of("/usr/bin/footprint"))) {
                Matcher footprint = FOOTPRINT.matcher(output("/usr/bin/footprint", "-p", pid, "-f", "bytes"));
                if (footprint.find()) return Long.parseLong(footprint.group(1)) / 1024;
            }
            if (OS.isWindows()) return Windows.rssKb();
            return Long.parseLong(output("ps", "-o", "rss=", "-p", pid).trim());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
