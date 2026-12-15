/*
 * Copyright (c) 2026 Haifeng Li. All rights reserved.
 *
 * SPDX-License-Identifier: BUSL-1.1
 *
 * This software is licensed under the Business Source License version 1.1 (BSL 1.1).
 * Use of this work is governed by the BSL 1.1 terms and conditions set forth in
 * the studio/LICENSE file (or LICENSE file in standalone distributions) and at
 * https://mariadb.com/bsl11.
 *
 * Use of this work is strictly for evaluation and/or non-production purposes.
 * For commercial production use, please contact sales@aihalo.dev.
 *
 * Effective on the Change Date (four years from the first publication of this
 * version), this file automatically converts to the GNU Affero General Public
 * License version 3.0 (AGPLv3) or later.
 */
package smile;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link Main} entry point routing and exit-code propagation.
 *
 * @author Haifeng Li
 */
public class MainTest {

    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream outCapture;
    private ByteArrayOutputStream errCapture;

    @BeforeAll
    public static void setUpClass() {
        // Ensure smile.home points to a valid location so path normalization works.
        if (System.getProperty("smile.home") == null) {
            System.setProperty("smile.home", ".");
        }
    }

    @AfterAll
    public static void tearDownClass() {
    }

    @BeforeEach
    public void setUp() {
        originalOut = System.out;
        originalErr = System.err;
        outCapture = new ByteArrayOutputStream();
        errCapture = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outCapture));
        System.setErr(new PrintStream(errCapture));
    }

    @AfterEach
    public void tearDown() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    // ------------------------------------------------------------------
    // CLI routing – verify picocli help returns exit code 0 cleanly.
    // ------------------------------------------------------------------

    @Test
    public void testTrainHelpExitsCleanly() {
        assertEquals(0, Main.execute(new String[]{"train", "--help"}));
        assertDoesNotThrow(() -> Main.main(new String[]{"train", "--help"}));
    }

    @Test
    public void testPredictHelpExitsCleanly() {
        assertEquals(0, Main.execute(new String[]{"predict", "--help"}));
        assertDoesNotThrow(() -> Main.main(new String[]{"predict", "--help"}));
    }

    @Test
    public void testServeHelpExitsCleanly() {
        assertEquals(0, Main.execute(new String[]{"serve", "--help"}));
        assertDoesNotThrow(() -> Main.main(new String[]{"serve", "--help"}));
    }

    @Test
    public void testDriftHelpAndNonZeroExitCodePropagation() {
        assertEquals(0, Main.execute(new String[]{"drift", "--help"}));
        assertDoesNotThrow(() -> Main.main(new String[]{"drift", "--help"}));

        // Usage error propagates exit code 2
        assertEquals(2, Main.execute(new String[]{"drift", "inspect"}));
        // Verification failure propagates exit code 1 (used by CI gates)
        assertEquals(1, Main.execute(new String[]{
                "drift", "verify", "--model", "missing-model.sml", "--baseline", "missing.drift.bin"
        }));
    }
}
