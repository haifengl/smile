/*
 * Copyright (c) 2010-2026 Haifeng Li. All rights reserved.
 *
 * SMILE is free software: you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * SMILE is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with SMILE. If not, see <https://www.gnu.org/licenses/>.
 */
package smile.model;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InvalidClassException;
import java.io.ObjectOutputStream;
import java.io.StreamCorruptedException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.data.DataFrame;
import smile.data.formula.Formula;
import smile.data.measure.NominalScale;
import smile.data.type.DataTypes;
import smile.data.type.StructField;
import smile.data.type.StructType;
import smile.data.vector.DoubleVector;
import smile.data.vector.IntVector;
import smile.data.vector.NullableIntVector;
import smile.data.vector.ObjectVector;
import smile.data.vector.StringVector;
import smile.math.MathEx;
import smile.stat.hypothesis.PSI;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link DriftBaseline} ({@code SMLD} v1 binary container, schema binding,
 * {@code ObjectInputFilter} enforcement, thread safety, and offline {@link DriftBaseline#check} reports).
 */
public class DriftBaselineTest {

    @TempDir
    Path tempDir;

    @Test
    public void testGivenTrainedTreeModelsWhenFitAndWrittenThenSmldHeaderRoundTripsAndSharesAcrossModels()
            throws Exception {
        // Given
        MathEx.setSeed(19650218);
        SplittableRandom rng = new SplittableRandom(42L);
        int n = 1500;
        double[][] x = new double[n][4];
        int[] y = new int[n];
        double[] regY = new double[n];
        for (int i = 0; i < n; i++) {
            x[i][0] = rng.nextGaussian();
            x[i][1] = rng.nextGaussian() * 2.0 + 5.0;
            x[i][2] = rng.nextDouble() * 10.0;
            x[i][3] = rng.nextGaussian() - 3.0;
            y[i] = (x[i][0] + x[i][1] > 5.0) ? 1 : 0;
            regY[i] = 2.0 * x[i][0] - x[i][1] + rng.nextGaussian() * 0.1;
        }
        DataFrame trainDf = DataFrame.of(x, "f0", "f1", "f2", "f3").add(new IntVector("y", y));
        DataFrame regDf = DataFrame.of(x, "f0", "f1", "f2", "f3").add(new DoubleVector("y", regY));

        Properties rfProps = new Properties();
        rfProps.setProperty("smile.random_forest.trees", "20");
        ClassificationModel rfModel = Model.classification("random-forest", Formula.lhs("y"), trainDf, null, rfProps);

        Properties gbmProps = new Properties();
        gbmProps.setProperty("smile.gradient_boost.trees", "20");
        ClassificationModel gbmModel = Model.classification("gradient-boost", Formula.lhs("y"), trainDf, null, gbmProps);

        Properties adaProps = new Properties();
        adaProps.setProperty("smile.adaboost.trees", "15");
        ClassificationModel adaModel = Model.classification("ada-boost", Formula.lhs("y"), trainDf, null, adaProps);

        RegressionModel regRfModel = Model.regression("random-forest", Formula.lhs("y"), regDf, null, rfProps);

        Path sidecar = tempDir.resolve("shared.drift.bin");

        // When
        DriftBaseline fitted = DriftBaseline.fit(rfModel, trainDf, 10);
        fitted.write(sidecar);
        byte[] raw = Files.readAllBytes(sidecar);
        DriftBaseline loadedForRf = DriftBaseline.readAndValidate(sidecar, rfModel.schema(), true);
        DriftBaseline loadedForGbm = DriftBaseline.readAndValidate(sidecar, gbmModel.schema(), true);
        DriftBaseline adaBaseline = DriftBaseline.fit(adaModel, trainDf, 10);
        DriftBaseline regBaseline = DriftBaseline.fit(regRfModel, regDf, 10);

        // Then
        assertEquals((byte) 'S', raw[0]);
        assertEquals((byte) 'M', raw[1]);
        assertEquals((byte) 'L', raw[2]);
        assertEquals((byte) 'D', raw[3]);
        assertEquals(DriftBaseline.CURRENT_VERSION, raw[4]);
        assertEquals(DriftBaseline.SCOPE_RAW, raw[5]);
        assertNotNull(fitted.importance());
        assertNotNull(adaBaseline.importance());
        assertNotNull(regBaseline.importance());
        assertEquals(4, loadedForRf.coveredFeatures());
        assertEquals(4, loadedForRf.schemaFieldCount());
        assertArrayEquals(loadedForRf.schemaSha256(), loadedForGbm.schemaSha256());
        assertEquals(fitted, loadedForRf);
        assertEquals(fitted.hashCode(), loadedForRf.hashCode());
        assertTrue(fitted.toString().contains("DriftBaseline["));

        // Defensive accessor cloning: mutating returned arrays does not mutate the baseline
        byte[] shaCopy = loadedForRf.schemaSha256();
        shaCopy[0] ^= (byte) 0xFF;
        assertEquals(fitted, loadedForRf);
        double[] impCopy = loadedForRf.importance();
        impCopy[0] = -999.0;
        assertEquals(fitted, loadedForRf);
    }

    @Test
    public void testGivenCorruptedHeaderOrWrongSchemaOrGadgetPayloadWhenReadThenRejected() throws Exception {
        // Given
        double[][] x = new double[100][2];
        for (int i = 0; i < 100; i++) {
            x[i][0] = i * 1.0;
            x[i][1] = i * 2.0;
        }
        DataFrame df = DataFrame.of(x, "x1", "x2");
        StructType schema = df.schema();
        Path sidecar = tempDir.resolve("model.drift.bin");
        DriftBaseline.fit(schema, df, 10).write(sidecar);

        // When / Then: truncated header
        Path truncated = tempDir.resolve("truncated.drift.bin");
        Files.write(truncated, new byte[] {'S', 'M', 'L', 'D'});
        assertThrows(EOFException.class, () -> DriftBaseline.read(truncated));

        // When / Then: bad magic
        byte[] badMagic = Files.readAllBytes(sidecar);
        badMagic[0] = 'X';
        Path badMagicFile = tempDir.resolve("bad-magic.drift.bin");
        Files.write(badMagicFile, badMagic);
        assertThrows(StreamCorruptedException.class, () -> DriftBaseline.read(badMagicFile));

        // When / Then: flipped header byte triggers CRC-32 mismatch
        byte[] badCrc = Files.readAllBytes(sidecar);
        badCrc[16] ^= 0xFF;
        Path badCrcFile = tempDir.resolve("bad-crc.drift.bin");
        Files.write(badCrcFile, badCrc);
        StreamCorruptedException crcEx = assertThrows(
                StreamCorruptedException.class,
                () -> DriftBaseline.readAndValidate(badCrcFile, schema, true));
        assertTrue(crcEx.getMessage().contains("CRC-32 mismatch"));

        // When / Then: bad formatVersion, scope, flags, and coveredFeatures > schemaFieldCount with valid CRC
        assertThrows(StreamCorruptedException.class,
                () -> DriftBaseline.readAndValidate(new ByteArrayInputStream(buildHeader(2, 0, 0, schema, 2, 2)), "bad-ver", null, false));
        assertThrows(StreamCorruptedException.class,
                () -> DriftBaseline.readAndValidate(new ByteArrayInputStream(buildHeader(1, 1, 0, schema, 2, 2)), "bad-scope", null, false));
        assertThrows(StreamCorruptedException.class,
                () -> DriftBaseline.readAndValidate(new ByteArrayInputStream(buildHeader(1, 0, 0x0002, schema, 2, 2)), "bad-flags", null, false));
        assertThrows(StreamCorruptedException.class,
                () -> DriftBaseline.readAndValidate(new ByteArrayInputStream(buildHeader(1, 0, 0, schema, 1, 2)), "bad-counts", null, false));

        // When / Then: schema mismatch when requireSchemaMatch=true
        StructType differentSchema = new StructType(
                new StructField("x1", DataTypes.DoubleType),
                new StructField("x2_renamed", DataTypes.DoubleType));
        StreamCorruptedException shaEx = assertThrows(
                StreamCorruptedException.class,
                () -> DriftBaseline.readAndValidate(sidecar, differentSchema, true));
        assertTrue(shaEx.getMessage().contains("Schema SHA-256 mismatch"));

        // When / Then: lenient requireSchemaMatch=false allows an added unmonitored column
        StructType extendedSchema = new StructType(
                new StructField("x1", DataTypes.DoubleType),
                new StructField("extra_col", DataTypes.DoubleType),
                new StructField("x2", DataTypes.DoubleType));
        DriftBaseline lenient = DriftBaseline.readAndValidate(sidecar, extendedSchema, false);
        assertEquals(2, lenient.coveredFeatures());

        // When / Then: stream overload does not close caller's InputStream
        AtomicBoolean closed = new AtomicBoolean(false);
        byte[] validBytes = Files.readAllBytes(sidecar);
        try (var tracked = new FilterInputStream(new ByteArrayInputStream(validBytes)) {
            @Override
            public void close() throws IOException {
                closed.set(true);
                super.close();
            }
        }) {
            DriftBaseline fromStream = DriftBaseline.readAndValidate(tracked, "mem", schema, true);
            assertEquals(2, fromStream.coveredFeatures());
            assertFalse(closed.get(), "readAndValidate(InputStream, ...) must not close caller's stream");
        }

        // When / Then: disallowed gadget class blocked by INPUT_FILTER
        StructType singleSchema = new StructType(new StructField("x1", DataTypes.DoubleType));
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        baos.write(buildHeader(DriftBaseline.CURRENT_VERSION, DriftBaseline.SCOPE_RAW, 0, singleSchema, 1, 1));
        try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(new java.util.HashMap<String, String>());
        }
        Path gadgetFile = tempDir.resolve("gadget.drift.bin");
        Files.write(gadgetFile, baos.toByteArray());
        assertThrows(InvalidClassException.class,
                () -> DriftBaseline.readAndValidate(gadgetFile, singleSchema, true));
    }

    @Test
    public void testGivenCategoricalAndDateTimeColumnsWhenFitAndCheckedThenOmitsLevelStringsAndDetectsDrift()
            throws Exception {
        // Given
        NominalScale scale = new NominalScale("SENTINEL-ALPHA", "SENTINEL-BRAVO", "SENTINEL-CHARLIE");
        int n = 800;
        SplittableRandom rng = new SplittableRandom(7L);
        double[] trainNum = new double[n];
        int[] trainCat = new int[n];
        LocalDateTime[] ts = new LocalDateTime[n];
        for (int i = 0; i < n; i++) {
            trainNum[i] = rng.nextGaussian();
            trainCat[i] = i % 3;
            ts[i] = LocalDateTime.of(2026, 12, 1, 0, 0).plusMinutes(i);
        }
        DataFrame trainDf = new DataFrame(
                new DoubleVector("amount", trainNum),
                new ObjectVector<>(new StructField("event_ts", DataTypes.DateTimeType), ts),
                new IntVector(new StructField("channel", DataTypes.IntType, scale), trainCat));

        Path sidecar = tempDir.resolve("cat-subset.drift.bin");
        DriftBaseline baseline = DriftBaseline.fit(trainDf.schema(), trainDf, 10);
        baseline.write(sidecar);

        // When: inspect raw bytes for sentinel level strings
        String latin1 = new String(Files.readAllBytes(sidecar), StandardCharsets.ISO_8859_1);
        DriftBaseline loaded = DriftBaseline.readAndValidate(sidecar, trainDf.schema(), true);

        // Stable sample (both with modelSchema and without modelSchema)
        DriftBaseline.Report stableReport = loaded.check(trainDf, trainDf.schema());
        DriftBaseline.Report noSchemaReport = loaded.check(trainDf);

        // Shifted sample with string categorical labels including an unseen label
        double[] shiftedNum = new double[n];
        String[] shiftedCatLabels = new String[n];
        for (int i = 0; i < n; i++) {
            shiftedNum[i] = rng.nextGaussian() + 1.8;
            shiftedCatLabels[i] = (i % 4 == 0) ? "UNSEEN-DELTA" : "SENTINEL-ALPHA";
        }
        DataFrame shiftedDf = new DataFrame(
                new DoubleVector("amount", shiftedNum),
                new StringVector("channel", shiftedCatLabels));
        DriftBaseline.Report shiftedReport = loaded.check(shiftedDf, trainDf.schema());

        // Then
        assertFalse(latin1.contains("SENTINEL-ALPHA"));
        assertFalse(latin1.contains("SENTINEL-BRAVO"));
        assertFalse(latin1.contains("SENTINEL-CHARLIE"));
        assertEquals(3, loaded.schemaFieldCount());
        assertEquals(2, loaded.coveredFeatures());

        assertEquals(PSI.Severity.STABLE, stableReport.maxSeverity());
        assertEquals(PSI.Severity.STABLE, noSchemaReport.maxSeverity());
        assertEquals(2, stableReport.features().size());
        assertNotNull(stableReport.features().get(0).ks());
        assertNull(stableReport.features().get(1).ks());
        assertEquals(0L, stableReport.features().get(1).unseenCount());

        assertEquals(PSI.Severity.SIGNIFICANT, shiftedReport.maxSeverity());
        assertEquals(PSI.Severity.SIGNIFICANT, shiftedReport.features().get(0).severity());
        assertTrue(shiftedReport.features().get(0).ks().d() >= 0.40);
        assertEquals(n / 4L, shiftedReport.features().get(1).unseenCount());
        assertTrue(shiftedReport.toString().contains("Drift Check Report"));
    }

    @Test
    public void testGivenNullsNaNsCustomNominalScaleAndReorderedSampleScaleWhenFitAndCheckedThenHandledSafely() {
        // Given: custom integer-coded NominalScale {10 -> "LOW", 20 -> "MED", 30 -> "HIGH"}
        NominalScale customScale = new NominalScale(new int[]{10, 20, 30}, new String[]{"LOW", "MED", "HIGH"});
        StructType modelSchema = new StructType(
                new StructField("score", DataTypes.DoubleType),
                new StructField("tier", DataTypes.IntType, customScale));

        int n = 300;
        double[] scores = new double[n];
        int[] tiers = new int[n];
        BitSet tierNulls = new BitSet(n);
        for (int i = 0; i < n; i++) {
            scores[i] = (i % 30 == 0) ? Double.NaN : (i % 20 == 1 ? Double.POSITIVE_INFINITY : i * 0.1);
            if (i % 15 == 0) {
                tierNulls.set(i);
                tiers[i] = 10; // underlying raw slot must be ignored because nullMask is set
            } else {
                tiers[i] = new int[]{10, 20, 30}[i % 3];
            }
        }
        DataFrame trainDf = new DataFrame(
                new DoubleVector("score", scores),
                new NullableIntVector(new StructField("tier", DataTypes.NullableIntType, customScale), tiers, tierNulls));

        // When: fit skips null/NaN/Infinity cleanly and encodes custom codes as 0-based factors
        DriftBaseline baseline = DriftBaseline.fit(modelSchema, trainDf, 10);

        // Check with reordered NominalScale in sample (values 0="HIGH", 1="LOW", 2="MED")
        NominalScale reorderedSampleScale = new NominalScale("HIGH", "LOW", "MED");
        int[] reorderedCodes = new int[n];
        for (int i = 0; i < n; i++) {
            // Same distribution as trainDf: LOW(1), MED(2), HIGH(0) equally
            reorderedCodes[i] = switch (i % 3) {
                case 0 -> 1; // LOW
                case 1 -> 2; // MED
                default -> 0; // HIGH
            };
        }
        DataFrame reorderedSample = new DataFrame(
                new DoubleVector("score", scores),
                new IntVector(new StructField("tier", DataTypes.IntType, reorderedSampleScale), reorderedCodes));
        DriftBaseline.Report reorderedReport = baseline.check(reorderedSample, modelSchema);

        // Check with Double.NaN, Infinity, and fractional numbers in categorical column -> all mapped to unseen
        double[] nanTiers = new double[]{Double.NaN, Double.POSITIVE_INFINITY, 10.0, 20.0, 30.0, 15.5};
        DataFrame nanCatSample = new DataFrame(
                new DoubleVector("score", new double[]{1.0, 2.0, 3.0, 4.0, 5.0, 6.0}),
                new DoubleVector("tier", nanTiers));
        DriftBaseline.Report nanCatReport = baseline.check(nanCatSample, modelSchema);

        Object[] weirdObjTiers = new Object[]{Boolean.TRUE, null, "LOW", "MED", "HIGH", "UNKNOWN"};
        DataFrame weirdObjSample = new DataFrame(
                new DoubleVector("score", new double[]{1.0, 2.0, 3.0, 4.0, 5.0, 6.0}),
                new ObjectVector<>(new StructField("tier", DataTypes.ObjectType), weirdObjTiers));
        DriftBaseline.Report weirdObjReport = baseline.check(weirdObjSample, modelSchema);

        // All-NaN numeric column must be rejected
        DataFrame allNanTrain = new DataFrame(
                new DoubleVector("score", new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}),
                new IntVector(new StructField("tier", DataTypes.IntType, customScale), new int[]{10, 20, 30}));

        // Then
        assertEquals(PSI.Severity.STABLE, reorderedReport.maxSeverity());
        assertEquals(0L, reorderedReport.features().get(1).unseenCount(),
                "Reordered sample NominalScale must remap via level names with zero unseen counts");
        assertEquals(3L, nanCatReport.features().get(1).unseenCount(),
                "NaN, Infinity, and fractional numbers must count as unseen rather than category 0");
        assertEquals(3L, weirdObjReport.features().get(1).unseenCount(),
                "Boolean, null, and unknown strings must count as unseen without throwing ClassCastException");
        assertThrows(IllegalArgumentException.class, () -> DriftBaseline.fit(modelSchema, allNanTrain, 10));
    }

    @Test
    public void testGivenSharedBaselineWhenCheckedConcurrentlyThenThreadSafeWithoutSketchCorruption() throws Exception {
        // Given: n = 350 (not a multiple of IQAgent's 1000 batch size, verifying flush on fit/read)
        SplittableRandom rng = new SplittableRandom(123L);
        int n = 350;
        double[][] x = new double[n][4];
        for (int i = 0; i < n; i++) {
            for (int c = 0; c < 4; c++) {
                x[i][c] = rng.nextGaussian() + c;
            }
        }
        DataFrame df = DataFrame.of(x, "f0", "f1", "f2", "f3");
        Path file = tempDir.resolve("concurrent.drift.bin");
        DriftBaseline.fit(df.schema(), df, 10).write(file);
        DriftBaseline shared = DriftBaseline.read(file);

        // When: 12 threads run check() simultaneously against the same shared DriftBaseline
        int threads = 12;
        var pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<DriftBaseline.Report>> tasks = new ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                tasks.add(() -> shared.check(df));
            }
            List<Future<DriftBaseline.Report>> futures = pool.invokeAll(tasks);

            // Then: every concurrent report succeeds deterministically and matches STABLE
            for (Future<DriftBaseline.Report> future : futures) {
                DriftBaseline.Report r = future.get();
                assertEquals(PSI.Severity.STABLE, r.maxSeverity());
                assertEquals(4, r.features().size());
                for (DriftBaseline.FeatureDrift f : r.features()) {
                    assertNotNull(f.ks());
                    assertTrue(Double.isFinite(f.ks().d()));
                    assertTrue(f.ks().d() < 0.05);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static byte[] buildHeader(
            int version, int scope, int flags, StructType schema, int fieldCount, int covered) {
        byte[] header = new byte[DriftBaseline.HEADER_SIZE];
        ByteBuffer buf = ByteBuffer.wrap(header);
        buf.putInt(DriftBaseline.MAGIC);
        buf.put((byte) version);
        buf.put((byte) scope);
        buf.putShort((short) flags);
        buf.put(DriftBaseline.computeSchemaSha256(schema));
        buf.putShort((short) fieldCount);
        buf.putShort((short) covered);
        CRC32 crc = new CRC32();
        crc.update(header, 0, DriftBaseline.HEADER_SIZE - 4);
        buf.putInt((int) crc.getValue());
        return header;
    }
}
