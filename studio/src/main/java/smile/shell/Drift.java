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

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;
import smile.data.DataFrame;
import smile.data.type.StructType;
import smile.io.Read;
import smile.model.DriftBaseline;
import smile.model.Model;
import smile.stat.hypothesis.PSI;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * CLI entry point for building, inspecting, verifying, and evaluating
 * {@link DriftBaseline} ({@code SMLD} / {@code .drift.bin}) sidecars.
 *
 * <pre>
 * smile drift build   --model &lt;m.sml&gt; --data &lt;train.csv&gt; [--format &lt;fmt&gt;] [--bins 10] [--out &lt;m.drift.bin&gt;]
 * smile drift inspect &lt;m.drift.bin&gt; [--json]
 * smile drift verify  --model &lt;m.sml&gt; --baseline &lt;m.drift.bin&gt;
 * smile drift check   --baseline &lt;m.drift.bin&gt; --data &lt;new.csv&gt; [--model &lt;m.sml&gt;] [--format &lt;fmt&gt;] [--json] [--fail-on moderate|significant]
 * </pre>
 *
 * @author Haifeng Li
 */
@Command(
        name = "smile drift",
        versionProvider = VersionProvider.class,
        description = "Build, inspect, verify, and check model drift baselines.",
        mixinStandardHelpOptions = true,
        subcommands = {
                Drift.Build.class,
                Drift.Inspect.class,
                Drift.Verify.class,
                Drift.Check.class
        }
)
public class Drift implements Callable<Integer> {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Spec
    private CommandSpec spec;

    @Override
    public Integer call() {
        spec.commandLine().usage(System.out);
        return 0;
    }

    /**
     * Fits and writes an {@code SMLD} drift baseline sidecar from a trained
     * {@code .sml} model and its training dataset.
     */
    @Command(
            name = "build",
            versionProvider = VersionProvider.class,
            description = "Build a schema-bound .drift.bin baseline sidecar from a model and training dataset.",
            mixinStandardHelpOptions = true
    )
    public static class Build implements Callable<Integer> {
        @Option(names = {"-m", "--model"}, required = true, paramLabel = "<file>",
                description = "The trained SMILE .sml model file.")
        private File model;

        @Option(names = {"-d", "--data"}, required = true, paramLabel = "<file>",
                description = "The training dataset file.")
        private File data;

        @Option(names = {"--format"}, paramLabel = "<spec>",
                description = "Optional data file format specification.")
        private String format;

        @Option(names = {"--bins"}, defaultValue = "10", paramLabel = "<n>",
                description = "Number of quantile bins for numeric PSI baselines (default: ${DEFAULT-VALUE}).")
        private int bins;

        @Option(names = {"-o", "--out"}, paramLabel = "<file>",
                description = "Output .drift.bin file path (defaults to <model-stem>.drift.bin).")
        private File out;

        @Override
        public Integer call() throws Exception {
            if (bins < 2) {
                System.err.println("Error: --bins must be >= 2, got " + bins);
                return 2;
            }
            Path modelPath = model.toPath().toAbsolutePath().normalize();
            Path outPath;
            if (out != null) {
                outPath = out.toPath().toAbsolutePath().normalize();
            } else {
                String fileName = modelPath.getFileName().toString();
                int dot = fileName.lastIndexOf('.');
                String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
                outPath = modelPath.resolveSibling(stem + ".drift.bin");
            }

            Model m = Model.read(modelPath);
            DataFrame df = Read.data(data.getCanonicalPath(), format);
            DriftBaseline baseline = DriftBaseline.fit(m, df, bins);
            baseline.write(outPath);

            System.out.printf(Locale.ROOT,
                    "Wrote SMLD baseline: %s (schemaSha256=%s, covered=%d/%d, importance=%s)%n",
                    outPath,
                    baseline.schemaSha256Hex(),
                    baseline.coveredFeatures(),
                    baseline.schemaFieldCount(),
                    baseline.importance() != null);
            return 0;
        }
    }

    /**
     * Inspects an {@code SMLD} drift baseline sidecar without requiring the model file.
     */
    @Command(
            name = "inspect",
            versionProvider = VersionProvider.class,
            description = "Inspect metadata and feature baselines inside a .drift.bin sidecar.",
            mixinStandardHelpOptions = true
    )
    public static class Inspect implements Callable<Integer> {
        @Parameters(index = "0", arity = "0..1", paramLabel = "<file>",
                description = "The .drift.bin baseline file.")
        private File baselineArg;

        @Option(names = {"-b", "--baseline"}, paramLabel = "<file>",
                description = "The .drift.bin baseline file.")
        private File baselineOpt;

        @Option(names = {"--json"}, description = "Emit output as JSON.")
        private boolean json;

        @Override
        public Integer call() throws Exception {
            if (baselineOpt != null && baselineArg != null) {
                System.err.println("Error: Specify the .drift.bin file either via --baseline or as a positional argument, not both.");
                return 2;
            }
            File target = baselineOpt != null ? baselineOpt : baselineArg;
            if (target == null) {
                System.err.println("Error: Specify a .drift.bin file as a positional argument or via --baseline.");
                return 2;
            }
            Path path = target.toPath().toAbsolutePath().normalize();
            DriftBaseline baseline = DriftBaseline.read(path);
            PSI.Baseline[] featureBaselines = baseline.baselines();
            double[] importances = baseline.importance();

            if (json) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("file", path.getFileName().toString());
                root.put("formatVersion", baseline.formatVersion());
                root.put("scope", baseline.scope() == DriftBaseline.SCOPE_RAW ? "RAW" : baseline.scope());
                root.put("schemaSha256", baseline.schemaSha256Hex());
                root.put("schemaFieldCount", baseline.schemaFieldCount());
                root.put("coveredFeatures", baseline.coveredFeatures());
                root.put("hasImportance", importances != null);
                List<Map<String, Object>> features = new ArrayList<>(featureBaselines.length);
                for (int i = 0; i < featureBaselines.length; i++) {
                    PSI.Baseline b = featureBaselines[i];
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("index", i);
                    entry.put("feature", b.feature());
                    entry.put("type", b.isCategorical() ? "CATEGORICAL" : "NUMERIC");
                    entry.put("bins", b.numBins());
                    if (importances != null) {
                        entry.put("importance", finiteOrNull(importances[i]));
                    }
                    features.add(entry);
                }
                root.put("features", features);
                System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root));
                return 0;
            }

            System.out.println("SMLD Baseline: " + path.getFileName());
            System.out.println("  formatVersion:    " + baseline.formatVersion());
            System.out.println("  scope:            " + (baseline.scope() == DriftBaseline.SCOPE_RAW ? "RAW (0)" : baseline.scope()));
            System.out.println("  schemaSha256:     " + baseline.schemaSha256Hex());
            System.out.println("  schemaFieldCount: " + baseline.schemaFieldCount());
            System.out.println("  coveredFeatures:  " + baseline.coveredFeatures());
            System.out.println("  hasImportance:    " + (importances != null));
            for (int i = 0; i < featureBaselines.length; i++) {
                PSI.Baseline b = featureBaselines[i];
                String kind = b.isCategorical() ? "CATEGORICAL" : "NUMERIC";
                String impStr = importances != null
                        ? String.format(Locale.ROOT, ", importance=%.4f", importances[i])
                        : "";
                System.out.println("  [" + i + "] " + b.feature() + " (" + kind + ", bins=" + b.numBins() + impStr + ")");
            }
            return 0;
        }
    }

    /**
     * Verifies that an {@code SMLD} drift baseline matches a specific {@code .sml} model.
     */
    @Command(
            name = "verify",
            versionProvider = VersionProvider.class,
            description = "Verify that a .drift.bin sidecar matches a .sml model schema.",
            mixinStandardHelpOptions = true
    )
    public static class Verify implements Callable<Integer> {
        @Option(names = {"-m", "--model"}, required = true, paramLabel = "<file>",
                description = "The .sml model file.")
        private File model;

        @Option(names = {"-b", "--baseline"}, paramLabel = "<file>",
                description = "The .drift.bin baseline file.")
        private File baselineOpt;

        @Parameters(index = "0", arity = "0..1", paramLabel = "<file>",
                description = "The .drift.bin baseline file.")
        private File baselineArg;

        @Override
        public Integer call() {
            if (baselineOpt != null && baselineArg != null) {
                System.err.println("Error: Specify the .drift.bin file either via --baseline or as a positional argument, not both.");
                return 2;
            }
            File target = baselineOpt != null ? baselineOpt : baselineArg;
            if (target == null) {
                System.err.println("Error: Specify a .drift.bin file via --baseline or as a positional argument.");
                return 2;
            }
            Path modelPath = model.toPath().toAbsolutePath().normalize();
            Path baselinePath = target.toPath().toAbsolutePath().normalize();
            try {
                Model m = Model.read(modelPath);
                DriftBaseline baseline = DriftBaseline.readAndValidate(baselinePath, m.schema(), true);
                System.out.printf(Locale.ROOT,
                        "PASS %s matches model %s (schemaSha256=%s, covered=%d/%d)%n",
                        baselinePath.getFileName(),
                        modelPath.getFileName(),
                        baseline.schemaSha256Hex(),
                        baseline.coveredFeatures(),
                        baseline.schemaFieldCount());
                return 0;
            } catch (Exception ex) {
                System.err.println("FAIL " + baselinePath.getFileName() + ": " + ex.getMessage());
                return 1;
            }
        }
    }

    /**
     * Evaluates offline batch feature drift (PSI + two-sample KS) on a new dataset
     * against a saved {@code .drift.bin} baseline.
     */
    @Command(
            name = "check",
            versionProvider = VersionProvider.class,
            description = "Evaluate offline batch feature drift (PSI and KS) on a dataset against a baseline.",
            mixinStandardHelpOptions = true
    )
    public static class Check implements Callable<Integer> {
        @Option(names = {"-b", "--baseline"}, required = true, paramLabel = "<file>",
                description = "The .drift.bin baseline file.")
        private File baseline;

        @Option(names = {"-d", "--data"}, required = true, paramLabel = "<file>",
                description = "The dataset file to evaluate for drift.")
        private File data;

        @Option(names = {"-m", "--model"}, paramLabel = "<file>",
                description = "Optional .sml model file to verify schema match and map categorical string labels.")
        private File model;

        @Option(names = {"--format"}, paramLabel = "<spec>",
                description = "Optional data file format specification.")
        private String format;

        @Option(names = {"--json"}, description = "Emit report as JSON.")
        private boolean json;

        @Option(names = {"--fail-on"}, paramLabel = "<severity>",
                description = "Exit with code 1 when max drift severity reaches this threshold: moderate or significant.")
        private String failOn;

        @Override
        public Integer call() throws Exception {
            PSI.Severity threshold = null;
            if (failOn != null && !failOn.isBlank()) {
                String normalized = failOn.trim().toUpperCase(Locale.ROOT);
                if ("MODERATE".equals(normalized)) {
                    threshold = PSI.Severity.MODERATE;
                } else if ("SIGNIFICANT".equals(normalized)) {
                    threshold = PSI.Severity.SIGNIFICANT;
                } else {
                    System.err.println("Error: --fail-on must be 'moderate' or 'significant', got: " + failOn);
                    return 2;
                }
            }

            Path baselinePath = baseline.toPath().toAbsolutePath().normalize();
            StructType modelSchema = null;
            DriftBaseline loaded;
            if (model != null) {
                Model m = Model.read(model.toPath().toAbsolutePath().normalize());
                modelSchema = m.schema();
                loaded = DriftBaseline.readAndValidate(baselinePath, modelSchema, true);
            } else {
                loaded = DriftBaseline.read(baselinePath);
            }

            DataFrame sample = Read.data(data.getCanonicalPath(), format);
            DriftBaseline.Report report = loaded.check(sample, modelSchema);

            if (json) {
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("baseline", baselinePath.getFileName().toString());
                root.put("schemaSha256", loaded.schemaSha256Hex());
                root.put("sampleSize", report.sampleSize());
                root.put("maxSeverity", report.maxSeverity().name());
                List<Map<String, Object>> features = new ArrayList<>(report.features().size());
                for (DriftBaseline.FeatureDrift f : report.features()) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("feature", f.feature());
                    entry.put("type", f.categorical() ? "CATEGORICAL" : "NUMERIC");
                    entry.put("psi", finiteOrNull(f.psi().psi()));
                    entry.put("tvd", finiteOrNull(f.psi().tvd()));
                    entry.put("severity", f.severity().name());
                    entry.put("unseenCount", f.unseenCount());
                    if (f.ks() != null) {
                        entry.put("ksD", finiteOrNull(f.ks().d()));
                        entry.put("ksPValue", finiteOrNull(f.ks().pvalue()));
                    }
                    if (Double.isFinite(f.importance())) {
                        entry.put("importance", f.importance());
                    }
                    features.add(entry);
                }
                root.put("features", features);
                System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root));
            } else {
                System.out.print(report);
            }

            if (threshold != null && report.maxSeverity().ordinal() >= threshold.ordinal()) {
                return 1;
            }
            return 0;
        }
    }

    private static Double finiteOrNull(double value) {
        return Double.isFinite(value) ? value : null;
    }
}
