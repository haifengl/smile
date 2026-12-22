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
package smile.torch;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import smile.deep.Torch;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Resolves every ATen schema name used by {@code smile.deep} against the loaded LibTorch (ADR-001), so that a
 * LibTorch upgrade that renames an operator or overload fails here instead of at run time. No operator is executed:
 * each call passes more arguments than any schema accepts, which the native side rejects after the schema lookup.
 *
 * @author Haifeng Li
 */
public class AtenSchemaTest {
    /** The pinned LibTorch release. */
    private static final String PINNED = "2.16.0";

    @BeforeAll
    static void requireDispatch() {
        assumeTrue(Aten.isAvailable(), "smile_aten_call is not in the loaded smile_torch build");
    }

    private static boolean resolves(String op) {
        var error = assertThrows(IllegalStateException.class, () -> Aten.call(op, new Object[64]));
        return error.getMessage().contains("too many arguments");
    }

    private static void assertAllResolve(Set<String> ops) {
        List<String> missing = ops.stream().filter(op -> !resolves(op)).toList();
        assertTrue(missing.isEmpty(), () -> "unresolved against LibTorch " + Torch.libtorchVersion() + ": " + missing);
    }

    @Test
    void testGivenLoadedLibraryThenLibTorchIsThePinnedVersion() {
        String version = Torch.libtorchVersion();
        assertTrue(version.equals(PINNED) || version.startsWith(PINNED + "+"), "LibTorch " + version);
    }

    @Test
    void testGivenUnknownNameThenItDoesNotResolve() {
        assertFalse(resolves("aten::smile_no_such_op"));
        assertFalse(resolves("aten::add.NoSuchOverload"));
    }

    @Test
    void testGivenAtenOpsConstantsThenAllResolve() throws IllegalAccessException {
        Set<String> ops = new TreeSet<>();
        for (var field : AtenOps.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) && field.getType() == String.class) {
                ops.add((String) field.get(null));
            }
        }
        assertFalse(ops.isEmpty());
        assertAllResolve(ops);
    }

    /** Names still written inline (mostly by smile.llm). Names assembled at run time are not seen. */
    @Test
    void testGivenInlineOpLiteralsInMainSourcesThenAllResolve() throws IOException {
        Path root = Path.of("deep/src/main/java");
        assumeTrue(Files.isDirectory(root), "sources not found from " + Path.of("").toAbsolutePath());
        Pattern literal = Pattern.compile("\"(aten::[A-Za-z0-9_.]+)\"");
        Set<String> ops = new TreeSet<>();
        try (var files = Files.walk(root)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                for (String line : Files.readAllLines(file)) {
                    if (line.strip().startsWith("*")) continue;   // Javadoc
                    var m = literal.matcher(line);
                    while (m.find()) ops.add(m.group(1));
                }
            }
        }
        assertFalse(ops.isEmpty());
        assertAllResolve(ops);
    }
}
