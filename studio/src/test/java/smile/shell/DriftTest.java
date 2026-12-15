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
package smile.shell;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.SplittableRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import smile.math.MathEx;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for the {@code smile drift} CLI subcommands ({@code build}, {@code inspect},
 * {@code verify}, and {@code check}).
 */
public class DriftTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Path IRIS_ARFF = Path.of("base/src/test/resources/data/weka/iris.arff");

    @TempDir
    Path tempDir;

    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream outCapture;
    private ByteArrayOutputStream errCapture;

    @BeforeAll
    public static void setUpClass() {
        MathEx.setSeed(19650218);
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

    @Test
    public void testGivenTrainedIrisModelWhenBuildInspectVerifyAndCheckThenAllSubcommandsSucceed() throws Exception {
        // Given: train a RandomForest model on iris.arff
        Path modelFile = tempDir.resolve("iris_rf.sml");
        int trainRc = new CommandLine(new Train()).execute(
                "-d", IRIS_ARFF.toString(),
                "-m", modelFile.toString(),
                "random-forest", "--trees", "30");
        assertEquals(0, trainRc);
        outCapture.reset();

        // When: build default sidecar (<model-stem>.drift.bin)
        int buildRc = new CommandLine(new Drift()).execute(
                "build",
                "--model", modelFile.toString(),
                "--data", IRIS_ARFF.toString(),
                "--bins", "10");
        Path defaultSidecar = tempDir.resolve("iris_rf.drift.bin");

        // Then
        assertEquals(0, buildRc);
        assertTrue(Files.isRegularFile(defaultSidecar));
        assertTrue(outCapture.toString().contains("Wrote SMLD baseline"));

        // When: inspect (text + JSON)
        outCapture.reset();
        int inspectRc = new CommandLine(new Drift()).execute("inspect", defaultSidecar.toString());
        assertEquals(0, inspectRc);
        String inspectText = outCapture.toString();
        assertTrue(inspectText.contains("SMLD Baseline:"));
        assertTrue(inspectText.contains("hasImportance:    true"));

        outCapture.reset();
        int inspectJsonRc = new CommandLine(new Drift()).execute("inspect", "--json", defaultSidecar.toString());
        assertEquals(0, inspectJsonRc);
        JsonNode inspectNode = JSON.readTree(outCapture.toString());
        assertEquals(1, inspectNode.path("formatVersion").asInt());
        assertEquals(4, inspectNode.path("coveredFeatures").asInt());
        assertTrue(inspectNode.path("hasImportance").asBoolean());

        // When: verify matching model
        outCapture.reset();
        int verifyRc = new CommandLine(new Drift()).execute(
                "verify", "--model", modelFile.toString(), "--baseline", defaultSidecar.toString());
        assertEquals(0, verifyRc);
        assertTrue(outCapture.toString().contains("PASS"));

        // When: check against identical distribution -> STABLE and exit 0 even with --fail-on moderate
        outCapture.reset();
        int checkStableRc = new CommandLine(new Drift()).execute(
                "check",
                "--baseline", defaultSidecar.toString(),
                "--model", modelFile.toString(),
                "--data", IRIS_ARFF.toString(),
                "--fail-on", "moderate");
        assertEquals(0, checkStableRc);
        assertTrue(outCapture.toString().contains("maxSeverity=STABLE"));
    }

    @Test
    public void testGivenShiftedCsvSampleWhenCheckWithFailOnThresholdsThenHonorsModerateVsSignificantAndJson()
            throws Exception {
        // Given: train model on synthetic CSV and build baseline
        SplittableRandom rng = new SplittableRandom(99L);
        Path trainCsv = tempDir.resolve("train.csv");
        Path moderateCsv = tempDir.resolve("moderate.csv");
        Path shiftedCsv = tempDir.resolve("shifted.csv");
        StringBuilder trainSb = new StringBuilder("a,b,y\n");
        StringBuilder moderateSb = new StringBuilder("a,b,y\n");
        StringBuilder shiftSb = new StringBuilder("a,b,y\n");
        for (int i = 0; i < 600; i++) {
            double a = rng.nextGaussian();
            double b = rng.nextGaussian() * 2.0;
            int y = (a + b > 0.0) ? 1 : 0;
            trainSb.append(String.format(Locale.ROOT, "%.5f,%.5f,%d%n", a, b, y));
            // Mild ~0.42 sigma shift produces MODERATE PSI in [0.10, 0.25)
            moderateSb.append(String.format(Locale.ROOT, "%.5f,%.5f,%d%n", a + 0.42, b, y));
            shiftSb.append(String.format(Locale.ROOT, "%.5f,%.5f,%d%n", a + 2.5, b, y));
        }
        Files.writeString(trainCsv, trainSb.toString(), StandardCharsets.UTF_8);
        Files.writeString(moderateCsv, moderateSb.toString(), StandardCharsets.UTF_8);
        Files.writeString(shiftedCsv, shiftSb.toString(), StandardCharsets.UTF_8);

        Path modelFile = tempDir.resolve("synth.sml");
        Path baselineFile = tempDir.resolve("synth.drift.bin");
        assertEquals(0, new CommandLine(new Train()).execute(
                "-d", trainCsv.toString(),
                "--format", "header=true",
                "-m", modelFile.toString(),
                "logistic"));
        assertEquals(0, new CommandLine(new Drift()).execute(
                "build",
                "--model", modelFile.toString(),
                "--data", trainCsv.toString(),
                "--format", "header=true",
                "--out", baselineFile.toString()));

        // Also train a model with a different schema to test verify failure
        Path otherCsv = tempDir.resolve("other.csv");
        Files.writeString(otherCsv, trainSb.toString().replace("a,b,y", "x,b,y"), StandardCharsets.UTF_8);
        Path otherModel = tempDir.resolve("other.sml");
        assertEquals(0, new CommandLine(new Train()).execute(
                "-d", otherCsv.toString(),
                "--format", "header=true",
                "-m", otherModel.toString(),
                "logistic"));

        // When / Then: verify against mismatched model fails with exit 1
        errCapture.reset();
        int verifyMismatchRc = new CommandLine(new Drift()).execute(
                "verify", "--model", otherModel.toString(), "--baseline", baselineFile.toString());
        assertEquals(1, verifyMismatchRc);
        assertTrue(errCapture.toString().contains("FAIL"));

        // When / Then: verify against missing model fails cleanly with exit 1 and FAIL message
        errCapture.reset();
        int verifyMissingModelRc = new CommandLine(new Drift()).execute(
                "verify",
                "--model", tempDir.resolve("does-not-exist.sml").toString(),
                "--baseline", baselineFile.toString());
        assertEquals(1, verifyMissingModelRc);
        assertTrue(errCapture.toString().contains("FAIL"));

        // When / Then: moderate shift passes --fail-on significant (exit 0) but fails --fail-on moderate (exit 1)
        outCapture.reset();
        int checkModSigRc = new CommandLine(new Drift()).execute(
                "check",
                "--baseline", baselineFile.toString(),
                "--data", moderateCsv.toString(),
                "--format", "header=true",
                "--json",
                "--fail-on", "significant");
        JsonNode modNode = JSON.readTree(outCapture.toString());
        assertEquals("MODERATE", modNode.path("maxSeverity").asString());
        assertEquals(0, checkModSigRc);

        int checkModFailRc = new CommandLine(new Drift()).execute(
                "check",
                "--baseline", baselineFile.toString(),
                "--data", moderateCsv.toString(),
                "--format", "header=true",
                "--fail-on", "moderate");
        assertEquals(1, checkModFailRc);

        // When / Then: check shifted data with --json and --fail-on significant returns exit 1
        outCapture.reset();
        int checkShiftedRc = new CommandLine(new Drift()).execute(
                "check",
                "--baseline", baselineFile.toString(),
                "--data", shiftedCsv.toString(),
                "--format", "header=true",
                "--json",
                "--fail-on", "significant");
        assertEquals(1, checkShiftedRc);
        JsonNode reportNode = JSON.readTree(outCapture.toString());
        assertEquals("SIGNIFICANT", reportNode.path("maxSeverity").asString());
        assertEquals(600, reportNode.path("sampleSize").asInt());
        assertEquals(2, reportNode.path("features").size());
        assertEquals("SIGNIFICANT", reportNode.path("features").get(0).path("severity").asString());
        assertTrue(reportNode.path("features").get(0).path("ksD").asDouble() >= 0.40);
    }

    @Test
    public void testGivenInvalidCliOptionsOrAmbiguousArgumentsThenReturnsUsageExitCodeTwo() throws Exception {
        Path dummy = tempDir.resolve("dummy.drift.bin");
        Path dummyModel = tempDir.resolve("dummy.sml");

        // --bins < 2 -> exit 2
        assertEquals(2, new CommandLine(new Drift()).execute(
                "build", "--model", dummyModel.toString(), "--data", IRIS_ARFF.toString(), "--bins", "1"));

        // --fail-on invalid -> exit 2
        assertEquals(2, new CommandLine(new Drift()).execute(
                "check", "--baseline", dummy.toString(), "--data", IRIS_ARFF.toString(), "--fail-on", "bogus"));

        // Missing file argument in inspect and verify -> exit 2
        assertEquals(2, new CommandLine(new Drift()).execute("inspect"));
        assertEquals(2, new CommandLine(new Drift()).execute("verify", "--model", dummyModel.toString()));

        // Both --baseline and positional arg -> exit 2
        assertEquals(2, new CommandLine(new Drift()).execute(
                "inspect", "--baseline", dummy.toString(), dummy.toString()));
        assertEquals(2, new CommandLine(new Drift()).execute(
                "verify", "--model", dummyModel.toString(), "--baseline", dummy.toString(), dummy.toString()));
    }

    @Test
    public void testGivenCategoricalCsvModelWhenCheckWithModelThenMapsStringLabelsAndCountsUnseen() throws Exception {
        // Given: train a tree model on categorical ARFF with NominalScale predictors (weather.nominal.arff)
        Path weatherArff = Path.of("base/src/test/resources/data/weka/weather.nominal.arff");
        Path modelFile = tempDir.resolve("weather_dt.sml");
        Path baselineFile = tempDir.resolve("weather_dt.drift.bin");
        assertEquals(0, new CommandLine(new Train()).execute(
                "-d", weatherArff.toString(),
                "--formula", "play ~ .",
                "-m", modelFile.toString(),
                "cart"));
        assertEquals(0, new CommandLine(new Drift()).execute(
                "build",
                "--model", modelFile.toString(),
                "--data", weatherArff.toString(),
                "--out", baselineFile.toString()));

        // Build a CSV sample with string categorical labels including unseen category values
        Path sampleCsv = tempDir.resolve("weather_sample.csv");
        Files.writeString(sampleCsv, """
                outlook,temperature,humidity,windy,play
                sunny,hot,high,FALSE,no
                sunny,hot,high,TRUE,no
                overcast,hot,high,FALSE,yes
                stormy,mild,high,FALSE,yes
                stormy,cool,normal,FALSE,yes
                rainy,cool,normal,TRUE,no
                """, StandardCharsets.UTF_8);

        // When: check CSV against baseline using --model to supply NominalScale string labels
        outCapture.reset();
        int rc = new CommandLine(new Drift()).execute(
                "check",
                "--baseline", baselineFile.toString(),
                "--model", modelFile.toString(),
                "--data", sampleCsv.toString(),
                "--format", "header=true",
                "--json");

        // Then
        assertEquals(0, rc);
        JsonNode root = JSON.readTree(outCapture.toString());
        assertEquals(6, root.path("sampleSize").asInt());
        assertEquals(4, root.path("features").size());
        JsonNode outlook = root.path("features").get(0);
        assertEquals("outlook", outlook.path("feature").asString());
        assertEquals("CATEGORICAL", outlook.path("type").asString());
        assertEquals(2, outlook.path("unseenCount").asInt(),
                "Two 'stormy' rows must be counted as unseen categories");
    }
}
