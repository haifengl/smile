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

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.io.StreamCorruptedException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.zip.CRC32;
import smile.classification.AdaBoost;
import smile.classification.DecisionTree;
import smile.classification.GradientTreeBoost;
import smile.classification.RandomForest;
import smile.data.DataFrame;
import smile.data.measure.NominalScale;
import smile.data.type.StructField;
import smile.data.type.StructType;
import smile.sort.IQAgent;
import smile.stat.hypothesis.KSTest;
import smile.stat.hypothesis.PSI;

/**
 * Versioned, schema-bound binary container ({@code SMLD}, typically {@code <name>.drift.bin})
 * for model input-feature drift baselines, pairing {@link PSI.Baseline} bin distributions
 * with streaming {@link IQAgent} quantile sketches and optional training-time feature
 * importances.
 *
 * <p>Mirrors {@link Format} ({@code SMLM}) for {@link Model} files. Sidecars bind to a
 * model's predictor {@link StructType} via {@link #computeSchemaSha256(StructType)} so a
 * single baseline artifact can be shared across multiple models trained on the same schema
 * without storing categorical level strings on disk.</p>
 *
 * <h2>{@code SMLD} 48-Byte Header Layout (Big-Endian)</h2>
 * <pre>{@code
 * Offset  Size  Field             Description
 * 0       4 B   magic             ASCII "SMLD" (0x53 0x4D 0x4C 0x44)
 * 4       1 B   formatVersion     uint8 format version (currently 1)
 * 5       1 B   scope             uint8 (0 = RAW Model.schema() predictors, 1 = reserved EXPANDED)
 * 6       2 B   flags             uint16 bitfield (bit0 0x0001 = hasImportance)
 * 8      32 B   schemaSha256      Canonical SHA-256 of Model.schema()
 * 40      2 B   schemaFieldCount  uint16 total field count in Model.schema()
 * 42      2 B   coveredFeatures   uint16 count C of covered numeric + nominal baselines
 * 44      4 B   headerCrc         CRC-32 (uint32 big-endian) of bytes 0..43
 * 48     var    serializedPayload ObjectOutputStream(PSI.Baseline[C], IQAgent[C], double[] importanceOrNull)
 * }</pre>
 *
 * @param formatVersion    envelope format version ({@link #CURRENT_VERSION}).
 * @param scope            feature scope ({@link #SCOPE_RAW} for raw {@code Model.schema()} predictors).
 * @param schemaSha256     32-byte canonical SHA-256 of the predictor {@link StructType}.
 * @param schemaFieldCount total number of predictor fields in {@code Model.schema()}.
 * @param baselines        fitted {@link PSI.Baseline} per covered numeric/nominal column (length {@code C}).
 * @param refSketches      reference {@link IQAgent} per numeric column (length {@code C}; {@code null} at categorical indices).
 * @param importance       optional training-time feature importance per covered column (length {@code C}, or {@code null}).
 *
 * @author Haifeng Li
 */
public record DriftBaseline(
        int formatVersion,
        int scope,
        byte[] schemaSha256,
        int schemaFieldCount,
        PSI.Baseline[] baselines,
        IQAgent[] refSketches,
        double[] importance
) {
    /** 4-byte ASCII magic {@code "SMLD"} ({@code 0x534D4C44}). */
    public static final int MAGIC = 0x534D4C44;

    /** Current {@code SMLD} binary format version ({@code 1}). */
    public static final byte CURRENT_VERSION = 1;

    /** Fixed byte length of the {@code SMLD} envelope header ({@code 48}). */
    public static final int HEADER_SIZE = 48;

    /** Flag bit 0 ({@code 0x0001}): {@code importance[]} array is present in the payload. */
    public static final short FLAG_HAS_IMPORTANCE = 0x0001;

    /** Scope constant for raw predictor columns ({@code Model.schema()}). */
    public static final int SCOPE_RAW = 0;

    /** Scope constant reserved for formula-expanded predictor columns. */
    public static final int SCOPE_EXPANDED = 1;

    /** Domain prefix for canonical predictor schema hashing. */
    public static final String SCHEMA_HASH_HEADER = "SMILE-SCHEMA-v1\n";

    /**
     * Strict {@link ObjectInputFilter} allow-list for deserializing
     * {@code SMLD} baseline payloads.
     */
    public static final ObjectInputFilter INPUT_FILTER =
            ObjectInputFilter.Config.createFilter(
                    "maxdepth=8;maxrefs=200000;maxarray=65536;maxbytes=16777216;"
                            + "smile.stat.hypothesis.PSI$Baseline;"
                            + "[Lsmile.stat.hypothesis.PSI$Baseline;;"
                            + "smile.sort.IQAgent;"
                            + "[Lsmile.sort.IQAgent;;"
                            + "[D;[J;!*");

    /**
     * Compact constructor validating invariants, flushing reference quantile sketches
     * for read-only thread safety, and defensively copying arrays.
     */
    public DriftBaseline {
        if (formatVersion < 0 || formatVersion > 0xFF) {
            throw new IllegalArgumentException("formatVersion out of uint8 range: " + formatVersion);
        }
        if (scope < 0 || scope > 0xFF) {
            throw new IllegalArgumentException("scope out of uint8 range: " + scope);
        }
        Objects.requireNonNull(schemaSha256, "schemaSha256 must not be null");
        if (schemaSha256.length != 32) {
            throw new IllegalArgumentException("schemaSha256 must be 32 bytes, got " + schemaSha256.length);
        }
        Objects.requireNonNull(baselines, "baselines must not be null");
        Objects.requireNonNull(refSketches, "refSketches must not be null");
        if (baselines.length != refSketches.length) {
            throw new IllegalArgumentException(
                    "baselines.length (" + baselines.length + ") != refSketches.length (" + refSketches.length + ")");
        }
        if (importance != null && importance.length != baselines.length) {
            throw new IllegalArgumentException(
                    "importance.length (" + importance.length + ") != baselines.length (" + baselines.length + ")");
        }
        if (schemaFieldCount < baselines.length || schemaFieldCount > 0xFFFF) {
            throw new IllegalArgumentException(
                    "schemaFieldCount (" + schemaFieldCount + ") must be in [" + baselines.length + ", 65535]");
        }
        schemaSha256 = schemaSha256.clone();
        baselines = baselines.clone();
        refSketches = refSketches.clone();
        if (importance != null) {
            importance = importance.clone();
        }
        for (int i = 0; i < baselines.length; i++) {
            PSI.Baseline b = baselines[i];
            if (b == null) {
                throw new IllegalArgumentException("baselines[" + i + "] must not be null");
            }
            if (b.feature() == null || b.feature().isBlank()) {
                throw new IllegalArgumentException("baselines[" + i + "] has blank feature name");
            }
            if (b.numBins() < 2) {
                throw new IllegalArgumentException("baselines[" + i + "] must have at least 2 bins");
            }
            if (b.isCategorical()) {
                if (refSketches[i] != null) {
                    throw new IllegalArgumentException(
                            "Categorical feature '" + b.feature() + "' must not carry a reference IQAgent");
                }
            } else {
                if (refSketches[i] == null || refSketches[i].isEmpty()) {
                    throw new IllegalArgumentException(
                            "Numeric feature '" + b.feature() + "' requires a non-empty reference IQAgent");
                }
                // Flush any buffered batch so subsequent concurrent cdf()/quantiles() reads are read-only.
                refSketches[i].quantiles();
            }
        }
    }

    /**
     * Returns the canonical 32-byte SHA-256 digest of the predictor schema.
     * @return a defensive copy of the 32-byte schema digest.
     */
    @Override
    public byte[] schemaSha256() {
        return schemaSha256.clone();
    }

    /**
     * Returns the fitted baselines for the covered features.
     * @return a defensive copy of the per-feature {@link PSI.Baseline} array (length {@code C}).
     */
    @Override
    public PSI.Baseline[] baselines() {
        return baselines.clone();
    }

    /**
     * Returns the reference quantile sketches of the covered numeric features.
     * @return a defensive copy of the per-feature {@link IQAgent} array
     *         (length {@code C}; {@code null} at categorical indices).
     */
    @Override
    public IQAgent[] refSketches() {
        return refSketches.clone();
    }

    /**
     * Returns the training-time feature importances of the covered features.
     * @return a defensive copy of the per-feature importance array
     *         (length {@code C}), or {@code null} if not recorded.
     */
    @Override
    public double[] importance() {
        return importance != null ? importance.clone() : null;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof DriftBaseline other)) {
            return false;
        }
        if (formatVersion != other.formatVersion
                || scope != other.scope
                || schemaFieldCount != other.schemaFieldCount
                || !Arrays.equals(schemaSha256, other.schemaSha256)
                || !Arrays.equals(importance, other.importance)
                || baselines.length != other.baselines.length) {
            return false;
        }
        for (int i = 0; i < baselines.length; i++) {
            if (!baselineEquals(baselines[i], other.baselines[i])
                    || !sketchEquals(refSketches[i], other.refSketches[i])) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int h = Objects.hash(formatVersion, scope, schemaFieldCount);
        h = 31 * h + Arrays.hashCode(schemaSha256);
        h = 31 * h + Arrays.hashCode(importance);
        for (int i = 0; i < baselines.length; i++) {
            PSI.Baseline b = baselines[i];
            h = 31 * h + Objects.hash(b.feature(), b.isCategorical(), b.expectedCount());
            h = 31 * h + Arrays.hashCode(b.expectedProb());
            h = 31 * h + Arrays.hashCode(b.breaks());
            IQAgent s = refSketches[i];
            if (s != null) {
                h = 31 * h + Long.hashCode(s.count());
                h = 31 * h + Arrays.hashCode(s.quantiles());
                h = 31 * h + Arrays.hashCode(s.probabilities());
            }
        }
        return h;
    }

    @Override
    public String toString() {
        return String.format(Locale.ROOT,
                "DriftBaseline[formatVersion=%d, scope=%d, schemaSha256=%s, covered=%d/%d, hasImportance=%s]",
                formatVersion, scope, schemaSha256Hex(), baselines.length, schemaFieldCount, importance != null);
    }

    private static boolean baselineEquals(PSI.Baseline a, PSI.Baseline b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return Objects.equals(a.feature(), b.feature())
                && a.isCategorical() == b.isCategorical()
                && a.expectedCount() == b.expectedCount()
                && Arrays.equals(a.expectedProb(), b.expectedProb())
                && Arrays.equals(a.breaks(), b.breaks());
    }

    private static boolean sketchEquals(IQAgent a, IQAgent b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.count() == b.count()
                && Arrays.equals(a.quantiles(), b.quantiles())
                && Arrays.equals(a.probabilities(), b.probabilities());
    }

    /**
     * Per-feature drift evaluation result returned by {@link #check(DataFrame)} and
     * {@link #check(DataFrame, StructType)}.
     *
     * @param feature     feature name.
     * @param categorical {@code true} for nominal/categorical features, {@code false} for numeric.
     * @param psi         Population Stability Index result.
     * @param ks          two-sample streaming Kolmogorov-Smirnov test result ({@code null} for categorical features).
     * @param unseenCount count of out-of-vocabulary categorical observations (always {@code 0} for numeric features).
     * @param importance  training-time feature importance, or {@link Double#NaN} if not recorded in the baseline.
     */
    public record FeatureDrift(
            String feature,
            boolean categorical,
            PSI psi,
            KSTest ks,
            long unseenCount,
            double importance
    ) {
        /**
         * Returns the PSI severity classification for this feature.
         * @return the PSI drift severity.
         */
        public PSI.Severity severity() {
            return psi.severity();
        }
    }

    /**
     * Aggregate offline batch drift report across all covered baseline features.
     *
     * @param features    per-feature drift evaluations in baseline order.
     * @param sampleSize  number of rows in the evaluated sample {@link DataFrame}.
     * @param maxSeverity highest {@link PSI.Severity} observed across all features.
     */
    public record Report(
            List<FeatureDrift> features,
            long sampleSize,
            PSI.Severity maxSeverity
    ) {
        /**
         * Compact constructor defensively copying the per-feature evaluations.
         */
        public Report {
            features = List.copyOf(Objects.requireNonNull(features, "features must not be null"));
            Objects.requireNonNull(maxSeverity, "maxSeverity must not be null");
        }

        @Override
        public String toString() {
            boolean hasImportance = features.stream().anyMatch(f -> Double.isFinite(f.importance()));
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.ROOT,
                    "Drift Check Report (rows=%d, features=%d, maxSeverity=%s)%n",
                    sampleSize, features.size(), maxSeverity));
            if (hasImportance) {
                sb.append(String.format(Locale.ROOT,
                        "%-24s %-11s %10s %10s %10s %8s %10s  %-11s%n",
                        "Feature", "Type", "PSI", "KS D", "KS p-val", "Unseen", "Importance", "Severity"));
            } else {
                sb.append(String.format(Locale.ROOT,
                        "%-24s %-11s %10s %10s %10s %8s  %-11s%n",
                        "Feature", "Type", "PSI", "KS D", "KS p-val", "Unseen", "Severity"));
            }
            for (FeatureDrift f : features) {
                String type = f.categorical() ? "CATEGORICAL" : "NUMERIC";
                String ksD = f.ks() != null ? String.format(Locale.ROOT, "%.4f", f.ks().d()) : "-";
                String ksP = f.ks() != null ? String.format(Locale.ROOT, "%.4g", f.ks().pvalue()) : "-";
                if (hasImportance) {
                    String imp = Double.isFinite(f.importance())
                            ? String.format(Locale.ROOT, "%.4f", f.importance())
                            : "-";
                    sb.append(String.format(Locale.ROOT,
                            "%-24s %-11s %10.4f %10s %10s %8d %10s  %-11s%n",
                            f.feature(), type, f.psi().psi(), ksD, ksP, f.unseenCount(), imp, f.severity()));
                } else {
                    sb.append(String.format(Locale.ROOT,
                            "%-24s %-11s %10.4f %10s %10s %8d  %-11s%n",
                            f.feature(), type, f.psi().psi(), ksD, ksP, f.unseenCount(), f.severity()));
                }
            }
            return sb.toString();
        }
    }

    /**
     * Returns the number of covered numeric and categorical features ({@code C}).
     * @return the number of covered features.
     */
    public int coveredFeatures() {
        return baselines.length;
    }

    /**
     * Returns the lowercase 64-character hex string of {@link #schemaSha256()}.
     * @return the hex-encoded schema digest.
     */
    public String schemaSha256Hex() {
        return HexFormat.of().formatHex(schemaSha256);
    }

    /**
     * Computes the canonical 32-byte SHA-256 digest of a model's predictor schema.
     *
     * @param schema the predictor {@link StructType}.
     * @return 32-byte SHA-256 digest.
     */
    public static byte[] computeSchemaSha256(StructType schema) {
        Objects.requireNonNull(schema, "schema must not be null");
        StringBuilder sb = new StringBuilder(256);
        sb.append(SCHEMA_HASH_HEADER);
        for (int i = 0; i < schema.length(); i++) {
            StructField f = schema.field(i);
            sb.append(f.name()).append('\0').append(f.dtype().name()).append('\0');
            if (f.measure() instanceof NominalScale scale) {
                sb.append("NOMINAL:").append(scale.size()).append(':')
                        .append(String.join("\u001F", scale.levels())).append('\n');
            } else {
                sb.append("NUMERIC_OR_OTHER\n");
            }
        }
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    /**
     * Fits a {@link DriftBaseline} from a trained {@link Model} and its training
     * {@link DataFrame} using {@link PSI#DEFAULT_BINS} quantile bins for numeric features.
     *
     * @param model     the trained SMILE model.
     * @param trainData the training dataset containing the model's predictor columns.
     * @return fitted {@link DriftBaseline}.
     */
    public static DriftBaseline fit(Model model, DataFrame trainData) {
        return fit(model, trainData, PSI.DEFAULT_BINS);
    }

    /**
     * Fits a {@link DriftBaseline} from a trained {@link Model} and its training
     * {@link DataFrame}.
     *
     * @param model     the trained SMILE model.
     * @param trainData the training dataset containing the model's predictor columns.
     * @param nbins     number of quantile bins for numeric PSI baselines (&ge; 2).
     * @return fitted {@link DriftBaseline}.
     */
    public static DriftBaseline fit(Model model, DataFrame trainData, int nbins) {
        Objects.requireNonNull(model, "model must not be null");
        return fit(model, model.schema(), trainData, nbins);
    }

    /**
     * Fits a {@link DriftBaseline} directly from a predictor {@link StructType} and
     * training {@link DataFrame} using {@link PSI#DEFAULT_BINS} quantile bins.
     *
     * @param schema    the predictor schema.
     * @param trainData the training dataset.
     * @return fitted {@link DriftBaseline}.
     */
    public static DriftBaseline fit(StructType schema, DataFrame trainData) {
        return fit(null, schema, trainData, PSI.DEFAULT_BINS);
    }

    /**
     * Fits a {@link DriftBaseline} directly from a predictor {@link StructType} and
     * training {@link DataFrame}.
     *
     * @param schema    the predictor schema.
     * @param trainData the training dataset.
     * @param nbins     number of quantile bins for numeric PSI baselines (&ge; 2).
     * @return fitted {@link DriftBaseline}.
     */
    public static DriftBaseline fit(StructType schema, DataFrame trainData, int nbins) {
        return fit(null, schema, trainData, nbins);
    }

    /**
     * Fits a {@link DriftBaseline} from a predictor {@link StructType} and training
     * {@link DataFrame}, optionally extracting tree feature importances from {@code model}.
     *
     * <p>Zero categorical level strings are stored in the resulting artifact; nominal
     * columns are encoded strictly as 0-based factor indices {@code 0 .. K-1}.</p>
     *
     * @param model     optional SMILE model (may be {@code null} when fitting from {@code schema} alone).
     * @param schema    the predictor schema ({@code model.schema()}).
     * @param trainData the training dataset containing the predictor columns.
     * @param nbins     number of quantile bins for numeric PSI baselines (&ge; 2, default 10).
     * @return fitted {@link DriftBaseline}.
     */
    public static DriftBaseline fit(Model model, StructType schema, DataFrame trainData, int nbins) {
        Objects.requireNonNull(schema, "schema must not be null");
        Objects.requireNonNull(trainData, "trainData must not be null");
        if (trainData.isEmpty()) {
            throw new IllegalArgumentException("Training DataFrame must not be empty");
        }
        if (nbins < 2) {
            throw new IllegalArgumentException("nbins must be >= 2, got " + nbins);
        }

        byte[] schemaSha256 = computeSchemaSha256(schema);
        double[] rawImportance = extractModelImportance(model, schema.length());

        List<PSI.Baseline> baselineList = new ArrayList<>(schema.length());
        List<IQAgent> sketchList = new ArrayList<>(schema.length());
        List<Double> impList = rawImportance != null ? new ArrayList<>(schema.length()) : null;

        for (int i = 0; i < schema.length(); i++) {
            StructField field = schema.field(i);
            int colIdx = trainData.schema().indexOf(field.name());
            if (colIdx < 0) {
                throw new IllegalArgumentException(
                        "Training DataFrame is missing schema predictor column '" + field.name() + "'");
            }
            if (field.measure() instanceof NominalScale scale) {
                int numCategories = Math.max(2, scale.size());
                int[] codes = extractNominalCodes(trainData, colIdx, scale);
                baselineList.add(PSI.Baseline.categorical(field.name(), codes, numCategories));
                sketchList.add(null);
                if (impList != null) {
                    impList.add(rawImportance[i]);
                }
            } else if (field.isNumeric()) {
                double[] values = trainData.column(colIdx).toDoubleArray();
                PSI.Baseline b = PSI.Baseline.numeric(field.name(), values, nbins);
                IQAgent iq = new IQAgent(1000);
                for (double v : values) {
                    if (Double.isFinite(v)) {
                        iq.add(v);
                    }
                }
                // Flush the trailing batch so the serialized/in-memory sketch is read-only.
                iq.quantiles();
                baselineList.add(b);
                sketchList.add(iq);
                if (impList != null) {
                    impList.add(rawImportance[i]);
                }
            }
            // Non-numeric, non-nominal columns (Date, Time, DateTime, unmeasured String) are skipped.
        }

        double[] coveredImportance = null;
        if (impList != null) {
            coveredImportance = new double[impList.size()];
            for (int i = 0; i < impList.size(); i++) {
                coveredImportance[i] = impList.get(i);
            }
        }

        return new DriftBaseline(
                CURRENT_VERSION,
                SCOPE_RAW,
                schemaSha256,
                schema.length(),
                baselineList.toArray(PSI.Baseline[]::new),
                sketchList.toArray(IQAgent[]::new),
                coveredImportance);
    }

    /**
     * Writes this baseline to a file in the 48-byte {@code SMLD} container format.
     *
     * @param path destination file path.
     * @throws IOException if an I/O error occurs.
     */
    public void write(Path path) throws IOException {
        write(this, path);
    }

    /**
     * Writes a {@link DriftBaseline} to a file in the 48-byte {@code SMLD} container format.
     *
     * @param baseline the baseline artifact to write.
     * @param path     destination file path.
     * @throws IOException if an I/O error occurs.
     */
    public static void write(DriftBaseline baseline, Path path) throws IOException {
        Objects.requireNonNull(baseline, "baseline must not be null");
        Objects.requireNonNull(path, "path must not be null");
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(path))) {
            write(baseline, out);
        }
    }

    /**
     * Writes a {@link DriftBaseline} to an output stream in the {@code SMLD} format.
     * The caller-supplied {@code out} stream is flushed but not closed.
     *
     * @param baseline the baseline artifact.
     * @param out      destination output stream.
     * @throws IOException if an I/O error occurs.
     */
    public static void write(DriftBaseline baseline, OutputStream out) throws IOException {
        Objects.requireNonNull(baseline, "baseline must not be null");
        Objects.requireNonNull(out, "out must not be null");

        short flags = baseline.importance != null ? FLAG_HAS_IMPORTANCE : 0;
        byte[] header = new byte[HEADER_SIZE];
        ByteBuffer buf = ByteBuffer.wrap(header);
        buf.putInt(MAGIC);
        buf.put((byte) baseline.formatVersion);
        buf.put((byte) baseline.scope);
        buf.putShort(flags);
        buf.put(baseline.schemaSha256);
        buf.putShort((short) baseline.schemaFieldCount);
        buf.putShort((short) baseline.baselines.length);

        CRC32 crc = new CRC32();
        crc.update(header, 0, HEADER_SIZE - 4);
        buf.putInt((int) crc.getValue());

        out.write(header);
        ObjectOutputStream oos = new ObjectOutputStream(out);
        oos.writeObject(baseline.baselines);
        oos.writeObject(baseline.refSketches);
        if (baseline.importance != null) {
            oos.writeObject(baseline.importance);
        }
        oos.flush();
    }

    /**
     * Reads a {@link DriftBaseline} from an {@code SMLD} file without validating against
     * a specific model schema.
     *
     * @param path path to the {@code .drift.bin} file.
     * @return parsed {@link DriftBaseline}.
     * @throws IOException if the header, CRC, or serialized payload is invalid.
     */
    public static DriftBaseline read(Path path) throws IOException {
        return readAndValidate(path, null, false);
    }

    /**
     * Reads and validates an {@code SMLD} baseline sidecar against a model's predictor
     * {@link StructType}.
     *
     * @param path               path to the {@code .drift.bin} file.
     * @param expectedSchema     the model's predictor schema, or {@code null} to skip schema validation.
     * @param requireSchemaMatch whether to enforce exact {@code schemaSha256} and field-count equality.
     * @return validated {@link DriftBaseline}.
     * @throws IOException if the header, CRC, {@code schemaSha256}, or feature sub-sequence check fails.
     */
    public static DriftBaseline readAndValidate(
            Path path,
            StructType expectedSchema,
            boolean requireSchemaMatch) throws IOException {
        Objects.requireNonNull(path, "path must not be null");
        try (InputStream in = new BufferedInputStream(Files.newInputStream(path))) {
            return readAndValidate(in, path.toString(), expectedSchema, requireSchemaMatch);
        }
    }

    /**
     * Reads and validates an {@code SMLD} stream against an optional predictor {@link StructType}.
     * The caller-supplied {@code in} stream is left open so callers control its lifecycle.
     *
     * @param in                 input stream positioned at the start of the {@code SMLD} header.
     * @param sourceName         display name for diagnostic error messages.
     * @param expectedSchema     the model's predictor schema, or {@code null} to skip schema validation.
     * @param requireSchemaMatch whether to enforce exact {@code schemaSha256} and field-count equality.
     * @return validated {@link DriftBaseline}.
     * @throws IOException if the header, CRC, {@code schemaSha256}, or payload is invalid.
     */
    public static DriftBaseline readAndValidate(
            InputStream in,
            String sourceName,
            StructType expectedSchema,
            boolean requireSchemaMatch) throws IOException {
        Objects.requireNonNull(in, "InputStream must not be null");
        String label = sourceName != null ? sourceName : "<stream>";
        byte[] header = in.readNBytes(HEADER_SIZE);
        if (header.length < HEADER_SIZE) {
            throw new EOFException(String.format(
                    "Truncated SMLD header in '%s' (expected %d bytes, got %d)",
                    label, HEADER_SIZE, header.length));
        }

        ByteBuffer buf = ByteBuffer.wrap(header);
        int magic = buf.getInt();
        if (magic != MAGIC) {
            throw new StreamCorruptedException(String.format(
                    "Invalid SMLD magic in '%s' (expected 'SMLD')", label));
        }

        int formatVersion = Byte.toUnsignedInt(buf.get());
        int scope = Byte.toUnsignedInt(buf.get());
        int flags = Short.toUnsignedInt(buf.getShort());
        byte[] schemaSha256 = new byte[32];
        buf.get(schemaSha256);
        int schemaFieldCount = Short.toUnsignedInt(buf.getShort());
        int coveredFeatures = Short.toUnsignedInt(buf.getShort());
        long expectedCrc = Integer.toUnsignedLong(buf.getInt());

        CRC32 crc = new CRC32();
        crc.update(header, 0, HEADER_SIZE - 4);
        long actualCrc = crc.getValue();
        if (actualCrc != expectedCrc) {
            throw new StreamCorruptedException(String.format(
                    "Corrupted SMLD header in '%s': CRC-32 mismatch (expected 0x%08X, got 0x%08X)",
                    label, expectedCrc, actualCrc));
        }

        if (formatVersion != CURRENT_VERSION) {
            throw new StreamCorruptedException(String.format(
                    "Unsupported SMLD version %d in '%s' (expected %d)",
                    formatVersion, label, CURRENT_VERSION));
        }
        if (scope != SCOPE_RAW) {
            throw new StreamCorruptedException(String.format(
                    "Unsupported SMLD scope %d in '%s' (expected 0=RAW)",
                    scope, label));
        }
        if ((flags & ~FLAG_HAS_IMPORTANCE) != 0) {
            throw new StreamCorruptedException(String.format(
                    "Unsupported SMLD flags 0x%04X in '%s'", flags, label));
        }
        if (coveredFeatures > schemaFieldCount) {
            throw new StreamCorruptedException(String.format(
                    "Invalid SMLD feature counts in '%s': coveredFeatures (%d) > schemaFieldCount (%d)",
                    label, coveredFeatures, schemaFieldCount));
        }

        if (expectedSchema != null && requireSchemaMatch) {
            byte[] expectedSha = computeSchemaSha256(expectedSchema);
            if (!MessageDigest.isEqual(schemaSha256, expectedSha)) {
                throw new StreamCorruptedException(String.format(
                        "Schema SHA-256 mismatch for '%s': sidecar does not match model schema",
                        label));
            }
            if (expectedSchema.length() != schemaFieldCount) {
                throw new StreamCorruptedException(String.format(
                        "Schema field count mismatch in '%s': sidecar has %d, model has %d",
                        label, schemaFieldCount, expectedSchema.length()));
            }
        }

        PSI.Baseline[] baselines;
        IQAgent[] refSketches;
        double[] importance = null;
        try {
            ObjectInputStream ois = new ObjectInputStream(in);
            ois.setObjectInputFilter(INPUT_FILTER);
            Object bObj = ois.readObject();
            if (!(bObj instanceof PSI.Baseline[] bArr)) {
                throw new StreamCorruptedException("Expected PSI.Baseline[] in '" + label + "'");
            }
            baselines = bArr;

            Object sObj = ois.readObject();
            if (!(sObj instanceof IQAgent[] sArr)) {
                throw new StreamCorruptedException("Expected IQAgent[] in '" + label + "'");
            }
            refSketches = sArr;

            if ((flags & FLAG_HAS_IMPORTANCE) != 0) {
                Object iObj = ois.readObject();
                if (!(iObj instanceof double[] iArr)) {
                    throw new StreamCorruptedException("Expected double[] importance in '" + label + "'");
                }
                importance = iArr;
            }
        } catch (ClassNotFoundException ex) {
            throw new StreamCorruptedException("Disallowed or unknown class in '" + label + "': " + ex.getMessage());
        }

        if (baselines.length != coveredFeatures || refSketches.length != coveredFeatures) {
            throw new StreamCorruptedException(String.format(
                    "SMLD array length mismatch in '%s': header declared %d covered features, got %d baselines and %d sketches",
                    label, coveredFeatures, baselines.length, refSketches.length));
        }
        if (importance != null && importance.length != coveredFeatures) {
            throw new StreamCorruptedException(String.format(
                    "SMLD importance length mismatch in '%s': expected %d, got %d",
                    label, coveredFeatures, importance.length));
        }

        for (int i = 0; i < coveredFeatures; i++) {
            validateDeserializedFeature(i, baselines[i], refSketches[i], label);
        }

        if (expectedSchema != null) {
            validateSubsequence(expectedSchema, baselines, label);
        }

        return new DriftBaseline(
                formatVersion,
                scope,
                schemaSha256,
                schemaFieldCount,
                baselines,
                refSketches,
                importance);
    }

    private static void validateDeserializedFeature(
            int index, PSI.Baseline baseline, IQAgent sketch, String label) throws StreamCorruptedException {
        if (baseline == null) {
            throw new StreamCorruptedException("Null PSI.Baseline at index " + index + " in '" + label + "'");
        }
        try {
            String feature = baseline.feature();
            if (feature == null || feature.isBlank()) {
                throw new StreamCorruptedException("Blank feature name at index " + index + " in '" + label + "'");
            }
            double[] expectedProb = baseline.expectedProb();
            if (expectedProb == null || expectedProb.length < 2) {
                throw new StreamCorruptedException(
                        "Invalid expectedProb array for feature '" + feature + "' in '" + label + "'");
            }
            if (baseline.isCategorical()) {
                if (sketch != null) {
                    throw new StreamCorruptedException(
                            "Unexpected non-null IQAgent for categorical feature '" + feature + "' in '" + label + "'");
                }
            } else {
                double[] breaks = baseline.breaks();
                if (breaks == null || breaks.length != expectedProb.length - 1) {
                    throw new StreamCorruptedException(
                            "Mismatched breakpoints length for numeric feature '" + feature + "' in '" + label + "'");
                }
                if (sketch == null || sketch.isEmpty()) {
                    throw new StreamCorruptedException(
                            "Missing or empty reference IQAgent for numeric feature '" + feature + "' in '" + label + "'");
                }
                // Flush buffered observations (if any) and validate internal IQAgent arrays.
                double[] quantiles = sketch.quantiles();
                double[] probs = sketch.probabilities();
                if (quantiles == null || probs == null || quantiles.length == 0 || quantiles.length != probs.length) {
                    throw new StreamCorruptedException(
                            "Corrupted reference IQAgent for numeric feature '" + feature + "' in '" + label + "'");
                }
            }
        } catch (StreamCorruptedException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new StreamCorruptedException(
                    "Corrupted deserialized baseline entry at index " + index + " in '" + label + "': " + ex.getMessage());
        }
    }

    /**
     * Evaluates offline batch feature drift of {@code sample} against this baseline.
     *
     * @param sample new/monitoring dataset containing the baseline's covered feature columns.
     * @return drift evaluation {@link Report}.
     */
    public Report check(DataFrame sample) {
        return check(sample, null);
    }

    /**
     * Evaluates offline batch feature drift of {@code sample} against this baseline,
     * optionally using {@code modelSchema} to verify schema compatibility and resolve
     * {@link NominalScale} string level labels in CSV/text inputs.
     *
     * @param sample      new/monitoring dataset containing the baseline's covered feature columns.
     * @param modelSchema optional predictor schema from the corresponding {@link Model}.
     * @return drift evaluation {@link Report}.
     */
    public Report check(DataFrame sample, StructType modelSchema) {
        Objects.requireNonNull(sample, "sample DataFrame must not be null");
        if (sample.isEmpty()) {
            throw new IllegalArgumentException("Sample DataFrame must not be empty");
        }
        if (modelSchema != null) {
            byte[] expectedSha = computeSchemaSha256(modelSchema);
            if (!MessageDigest.isEqual(schemaSha256, expectedSha)) {
                throw new IllegalArgumentException("Baseline schemaSha256 does not match model schema");
            }
            try {
                validateSubsequence(modelSchema, baselines, "<in-memory>");
            } catch (StreamCorruptedException ex) {
                throw new IllegalArgumentException(ex.getMessage(), ex);
            }
        }

        List<FeatureDrift> results = new ArrayList<>(baselines.length);
        PSI.Severity maxSeverity = PSI.Severity.STABLE;

        for (int i = 0; i < baselines.length; i++) {
            PSI.Baseline b = baselines[i];
            int colIdx = sample.schema().indexOf(b.feature());
            if (colIdx < 0) {
                throw new IllegalArgumentException(
                        "Sample DataFrame is missing baseline feature column '" + b.feature() + "'");
            }

            double imp = importance != null ? importance[i] : Double.NaN;
            PSI psi;
            KSTest ks = null;
            long unseen = 0L;

            if (b.isCategorical()) {
                NominalScale modelScale = resolveModelNominalScale(b.feature(), modelSchema);
                PSI.Counter counter = b.newCounter();
                accumulateCategorical(sample, colIdx, modelScale, sample.schema().field(colIdx), counter);
                psi = counter.test();
                unseen = counter.unseenCount();
            } else {
                double[] values = sample.column(colIdx).toDoubleArray();
                PSI.Counter counter = b.newCounter();
                IQAgent sampleIq = new IQAgent(1000);
                for (double v : values) {
                    if (Double.isFinite(v)) {
                        counter.add(v);
                        sampleIq.add(v);
                    }
                }
                if (counter.count() == 0L) {
                    throw new IllegalArgumentException(
                            "Sample column '" + b.feature() + "' contains no finite numeric observations");
                }
                psi = counter.test();
                if (refSketches[i] != null && !refSketches[i].isEmpty() && !sampleIq.isEmpty()) {
                    ks = KSTest.test(refSketches[i], sampleIq);
                }
            }

            if (psi.severity().ordinal() > maxSeverity.ordinal()) {
                maxSeverity = psi.severity();
            }
            results.add(new FeatureDrift(b.feature(), b.isCategorical(), psi, ks, unseen, imp));
        }

        return new Report(results, sample.size(), maxSeverity);
    }

    private static NominalScale resolveModelNominalScale(String feature, StructType modelSchema) {
        if (modelSchema != null) {
            int idx = modelSchema.indexOf(feature);
            if (idx >= 0 && modelSchema.field(idx).measure() instanceof NominalScale scale) {
                return scale;
            }
        }
        return null;
    }

    private static Map<String, Integer> buildLabelToFactorMap(NominalScale scale) {
        String[] levels = scale.levels();
        Map<String, Integer> map = new HashMap<>(levels.length * 2);
        for (int i = 0; i < levels.length; i++) {
            map.put(levels[i], i);
        }
        return map;
    }

    private static Integer toExactInt(Number num) {
        if (num instanceof Byte || num instanceof Short || num instanceof Integer) {
            return num.intValue();
        }
        if (num instanceof Long l) {
            long v = l;
            return (v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE) ? (int) v : null;
        }
        double d = num.doubleValue();
        if (!Double.isFinite(d) || Math.rint(d) != d
                || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
            return null;
        }
        return (int) d;
    }

    private static void accumulateCategorical(
            DataFrame df,
            int colIdx,
            NominalScale modelScale,
            StructField sampleField,
            PSI.Counter counter) {
        var col = df.column(colIdx);
        NominalScale sampleScale = (sampleField.measure() instanceof NominalScale ns) ? ns : null;
        NominalScale targetScale = modelScale != null ? modelScale : sampleScale;
        Map<String, Integer> labelToFactor = targetScale != null ? buildLabelToFactorMap(targetScale) : null;
        boolean remapThroughSampleScale = sampleScale != null && targetScale != null && !sampleScale.equals(targetScale);

        int n = df.size();
        for (int r = 0; r < n; r++) {
            Object val = col.get(r);
            if (val == null) {
                counter.addCategorical(-1);
            } else if (val instanceof Number num) {
                Integer intVal = toExactInt(num);
                if (intVal == null) {
                    counter.addCategorical(-1);
                } else if (remapThroughSampleScale) {
                    String lvl = sampleScale.level(intVal);
                    Integer factor = lvl != null ? labelToFactor.get(lvl) : null;
                    counter.addCategorical(factor != null ? factor : -1);
                } else if (targetScale != null) {
                    counter.addCategorical(targetScale.contains(intVal) ? targetScale.factor(intVal) : -1);
                } else {
                    counter.addCategorical(intVal);
                }
            } else if (val instanceof String s) {
                if (labelToFactor != null) {
                    Integer factor = labelToFactor.get(s);
                    counter.addCategorical(factor != null ? factor : -1);
                } else {
                    try {
                        counter.addCategorical(Integer.parseInt(s.trim()));
                    } catch (NumberFormatException nfe) {
                        counter.addCategorical(-1);
                    }
                }
            } else if (labelToFactor != null && val instanceof Enum<?> e) {
                Integer factor = labelToFactor.get(e.toString());
                counter.addCategorical(factor != null ? factor : -1);
            } else {
                counter.addCategorical(-1);
            }
        }
    }

    private static void validateSubsequence(StructType schema, PSI.Baseline[] baselines, String sourceName)
            throws StreamCorruptedException {
        int schemaCursor = 0;
        for (PSI.Baseline b : baselines) {
            String target = b.feature();
            while (schemaCursor < schema.length() && !schema.field(schemaCursor).name().equals(target)) {
                schemaCursor++;
            }
            if (schemaCursor >= schema.length()) {
                throw new StreamCorruptedException(String.format(
                        "Baseline feature '%s' in '%s' is not an order-preserving sub-sequence of model schema",
                        target, sourceName));
            }
            StructField field = schema.field(schemaCursor);
            boolean schemaIsNominal = field.measure() instanceof NominalScale;
            if (b.isCategorical() != schemaIsNominal) {
                throw new StreamCorruptedException(String.format(
                        "Feature '%s' type mismatch in '%s': baseline categorical=%s, schema nominal=%s",
                        target, sourceName, b.isCategorical(), schemaIsNominal));
            }
            schemaCursor++;
        }
    }

    private static int[] extractNominalCodes(DataFrame df, int colIdx, NominalScale scale) {
        var col = df.column(colIdx);
        StructField sampleField = df.schema().field(colIdx);
        NominalScale sampleScale = (sampleField.measure() instanceof NominalScale ns) ? ns : null;
        boolean remapThroughSampleScale = sampleScale != null && !sampleScale.equals(scale);
        int n = df.size();
        int[] codes = new int[n];
        int k = Math.max(2, scale.size());
        Map<String, Integer> labelToFactor = buildLabelToFactorMap(scale);
        int validCount = 0;

        for (int r = 0; r < n; r++) {
            Object val = col.get(r);
            if (val == null) {
                continue;
            }
            Integer factor = null;
            if (val instanceof Number num) {
                Integer intVal = toExactInt(num);
                if (intVal != null) {
                    if (remapThroughSampleScale) {
                        String lvl = sampleScale.level(intVal);
                        if (lvl != null) {
                            factor = labelToFactor.get(lvl);
                        }
                    } else if (scale.contains(intVal)) {
                        factor = scale.factor(intVal);
                    }
                }
            } else if (val instanceof String s) {
                factor = labelToFactor.get(s);
            } else if (val instanceof Enum<?> e) {
                factor = labelToFactor.get(e.toString());
            }
            if (factor != null && factor >= 0 && factor < k) {
                codes[validCount++] = factor;
            }
        }
        if (validCount == 0) {
            throw new IllegalArgumentException(
                    "Training column '" + sampleField.name() + "' contains no valid nominal observations");
        }
        return validCount == n ? codes : Arrays.copyOf(codes, validCount);
    }

    private static double[] extractModelImportance(Model model, int expectedLen) {
        if (model == null) {
            return null;
        }
        double[] imp = null;
        if (model instanceof ClassificationModel cm) {
            var clf = cm.classifier();
            if (clf instanceof RandomForest rf) {
                imp = rf.importance();
            } else if (clf instanceof GradientTreeBoost gbm) {
                imp = gbm.importance();
            } else if (clf instanceof DecisionTree dt) {
                imp = dt.importance();
            } else if (clf instanceof AdaBoost ab) {
                imp = ab.importance();
            }
        } else if (model instanceof RegressionModel rm) {
            var reg = rm.regression();
            if (reg instanceof smile.regression.RandomForest rf) {
                imp = rf.importance();
            } else if (reg instanceof smile.regression.GradientTreeBoost gbm) {
                imp = gbm.importance();
            } else if (reg instanceof smile.regression.RegressionTree rt) {
                imp = rt.importance();
            }
        }
        if (imp != null && imp.length == expectedLen) {
            return Arrays.copyOf(imp, imp.length);
        }
        return null;
    }
}
