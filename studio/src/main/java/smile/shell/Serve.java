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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Starts web service for online prediction and LLM chat.
 *
 * @author Haifeng Li
 */
@Command(name = "smile serve", versionProvider = VersionProvider.class,
        description = "Start web service for online prediction and LLM chat.",
        mixinStandardHelpOptions = true)
public class Serve implements Callable<Integer> {

    // -------------------------------------------------------------------------
    // Model options
    // -------------------------------------------------------------------------
    @Option(names = {"-m", "--model"}, paramLabel = "<path>",
            description = "Model file or directory (loads .sml models, and .onnx if present; or HF repo ID).")
    String model;

    @Option(names = {"--sml-model"}, paramLabel = "<path>",
            description = "SMILE ML model (.sml) file or directory (smile.serve.model).")
    String smlModel;

    @Option(names = {"--onnx-model"}, paramLabel = "<path>",
            description = "ONNX model (.onnx) file or directory (smile.onnx.model).")
    String onnxModel;

    @Option(names = {"--chat-model", "--llm"}, paramLabel = "<model>",
            description = "LLM chat model directory or Hugging Face repo ID (smile.chat.model).")
    String chatModel;

    // -------------------------------------------------------------------------
    // Server & network options
    // -------------------------------------------------------------------------
    @Option(names = {"--host"}, description = "Network interface the server binds to (default: localhost).")
    String host = "localhost";

    @Option(names = {"-p", "--port"}, description = "HTTP listen port (default: 8888).")
    int port = 8888;

    @Option(names = {"--log-level"}, description = "Log level (default: INFO).")
    String logLevel = "INFO";

    // -------------------------------------------------------------------------
    // LLM / Chat execution and hardware knobs (smile.chat.*)
    // -------------------------------------------------------------------------
    @Option(names = {"--devices"}, description = "CUDA device index or comma-separated TP list (default: 0).")
    String devices = "0";

    @Option(names = {"--tp-size", "--tensor-parallel-size"},
            description = "Tensor-parallel world size (default: 1).")
    Integer tensorParallelSize;

    @Option(names = {"--max-batch-size"},
            description = "Maximum in-flight chat generations for continuous batching (default: 16).")
    Integer maxBatchSize;

    @Option(names = {"--max-decode-batch"},
            description = "Cap on requests per GPU decode step (0 = same as max-batch-size).")
    Integer maxDecodeBatch;

    @Option(names = {"--max-seq-len"},
            description = "Maximum sequence context length in tokens (0 = auto from model config).")
    Integer maxSeqLen;

    @Option(names = {"--prefill-budget"},
            description = "Max prompt tokens prefilled per scheduler tick (default: 2048).")
    Integer prefillBudget;

    @Option(names = {"--model-loader-threads"},
            description = "Number of background threads to download and load models (0 = auto).")
    Integer modelLoaderThreads;

    @Option(names = {"--mem-fraction-static"},
            description = "Fraction of GPU memory for static weights + DeltaNet + KV cache (default: 0.85).")
    Double memFractionStatic;

    @Option(names = {"--attention", "--attention-backend"},
            description = "Attention kernel backend: flashinfer or torch_native.")
    String attentionBackend = "flashinfer";

    @Option(names = {"--quantization"},
            description = "Weight GEMM quantization: auto, dense, fp8, nvfp4, or marlin.")
    String quantization = "auto";

    @Option(names = {"--speculative"}, negatable = true,
            description = "Enable or disable native MTP speculative decoding (default: true).")
    Boolean speculative;

    @Option(names = {"--speculative-tokens"},
            description = "Draft depth for MTP speculative decoding (0 = model default).")
    Integer speculativeTokens;

    @Option(names = {"--speculative-concurrency"},
            description = "Maximum concurrent requests that speculate at once (0 = unlimited).")
    Integer speculativeConcurrency;

    // -------------------------------------------------------------------------
    // KV Cache options (smile.chat.kv-cache.*)
    // -------------------------------------------------------------------------
    @Option(names = {"--kv-dtype"},
            description = "KV-cache element dtype: auto, bfloat16, float16, float32, fp8_e4m3, fp8_e5m2 (default: auto).")
    String kvDtype = "auto";

    @Option(names = {"--kv-page-size"},
            description = "Tokens per KV pool page (default: 16).")
    Integer kvPageSize;

    @Option(names = {"--prefix-reuse"}, negatable = true,
            description = "Enable or disable radix KV prefix reuse (default: true).")
    Boolean prefixReuse;

    // -------------------------------------------------------------------------
    // ONNX Runtime GenAI (OGA) fallback (smile.chat.oga.*)
    // -------------------------------------------------------------------------
    @Option(names = {"--oga"}, negatable = true,
            description = "Enable or disable ONNX Runtime GenAI fallback (default: true).")
    Boolean oga;

    @Option(names = {"--oga-provider"},
            description = "GenAI execution provider: auto, cuda, dml, cpu, npu, ryzenai, openvino, qnn.")
    String ogaProvider = "auto";

    @Option(names = {"--oga-precision"},
            description = "Olive/OGA precision override (e.g. int4, auto).")
    String ogaPrecision = "auto";

    // -------------------------------------------------------------------------
    // Database & storage options
    // -------------------------------------------------------------------------
    @Option(names = {"--db-url"},
            description = "JDBC connection URL for conversation history database.")
    String dbUrl;

    @Option(names = {"--db-kind"},
            description = "Database backend kind (h2 or postgresql).")
    String dbKind;

    @Option(names = {"--blob-path"},
            description = "Local directory for multimedia blob storage (forwarded to smile-chat with --with-chat).")
    String blobPath;

    // -------------------------------------------------------------------------
    // Companion Local AI Chat UI launcher (smile-chat)
    // -------------------------------------------------------------------------
    @Option(names = {"--with-chat"},
            description = "Also launch the companion smile-chat web/mobile app fronting this inference server.")
    boolean withChat = false;

    @Option(names = {"--chat-port"},
            description = "HTTP listen port for companion smile-chat when --with-chat is set (default: 8080).")
    int chatPort = 8080;

    // -------------------------------------------------------------------------
    // Generic passthrough options
    // -------------------------------------------------------------------------
    @Option(names = {"-D"}, mapFallbackValue = "",
            description = "Set a system property in the server process (-Dkey=value).")
    Map<String, String> systemProperties = new LinkedHashMap<>();

    @Option(names = {"-J", "--jvm-arg"},
            description = "Pass an option to the JVM (e.g. -J-Xmx16g).")
    List<String> jvmArgs = new ArrayList<>();

    @Override
    public Integer call() throws Exception {
        String home = System.getProperty("smile.home", ".");
        Path jar = findQuarkusJar(home);
        if (!Files.isRegularFile(jar)) {
            System.err.println("Error: SMILE Serve runner JAR not found at " + jar);
            System.err.println("Please build SMILE Serve first (e.g. ./gradlew :serve:build).");
            return 1;
        }

        if (withChat) {
            Path chatJar = Chat.findQuarkusJar(home);
            if (!Files.isRegularFile(chatJar)) {
                System.err.println("Error: SMILE Chat runner JAR not found at " + chatJar);
                System.err.println("Please build SMILE Chat first (e.g. ./gradlew :chat:build).");
                return 1;
            }
            if (chatPort == port) {
                System.err.println("Error: --chat-port (" + chatPort + ") must differ from --port (" + port + ").");
                return 1;
            }
        }

        List<String> command = buildCommand();
        var serveProcess = new ProcessBuilder(command).inheritIO().start();
        Process chatProcess = null;

        AtomicReference<Process> chatHolder = new AtomicReference<>();
        Thread shutdownHook = new Thread(() -> {
            Process c = chatHolder.get();
            if (c != null && c.isAlive()) {
                c.destroy();
                try {
                    if (!c.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        c.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    c.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
            if (serveProcess.isAlive()) {
                serveProcess.destroy();
                try {
                    // Give child process time to shut down gracefully on its own SIGINT
                    if (!serveProcess.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                        serveProcess.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    serveProcess.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
        }, "serve-launcher-shutdown");
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
            // JVM already shutting down
        }
        try {
            if (withChat) {
                String probeHost = formatHostForUri(host);
                if (!waitForServeReady(serveProcess, "http://" + probeHost + ":" + port + "/q/health/ready", Duration.ofSeconds(120))) {
                    System.err.println("Error: SMILE Serve did not become ready before launching smile-chat.");
                    serveProcess.destroy();
                    return serveProcess.isAlive() ? 1 : serveProcess.exitValue();
                }
                chatProcess = new ProcessBuilder(buildCompanionChatCommand()).inheritIO().start();
                chatHolder.set(chatProcess);
            }
            int code = serveProcess.waitFor();
            if (chatProcess != null && chatProcess.isAlive()) {
                chatProcess.destroy();
                if (!chatProcess.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    chatProcess.destroyForcibly();
                }
            }
            return code;
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // Already shutting down
            }
        }
    }

    /**
     * Builds the command line to launch the companion {@code smile-chat} process
     * when {@code --with-chat} is enabled.
     */
    List<String> buildCompanionChatCommand() {
        String upstreamHost = formatHostForUri(host);
        Chat chat = new Chat();
        chat.upstreamUrl = "http://" + upstreamHost + ":" + port;
        chat.host = host;
        chat.port = chatPort;
        chat.logLevel = logLevel;
        chat.dbUrl = dbUrl;
        chat.dbKind = dbKind;
        chat.blobPath = blobPath;
        return chat.buildCommand();
    }

    static String formatHostForUri(String rawHost) {
        if (rawHost == null || rawHost.isBlank() || "0.0.0.0".equals(rawHost) || "::".equals(rawHost)) {
            return "127.0.0.1";
        }
        String trimmed = rawHost.trim();
        if (trimmed.contains(":") && !(trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            return "[" + trimmed + "]";
        }
        return trimmed;
    }

    private static boolean waitForServeReady(Process serveProcess, String healthUrl, Duration timeout) {
        URI uri = URI.create(healthUrl);
        long deadline = System.nanoTime() + timeout.toNanos();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            while (System.nanoTime() < deadline) {
                if (!serveProcess.isAlive()) {
                    return false;
                }
                try {
                    HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET().build();
                    HttpResponse<Void> resp = client.send(req, HttpResponse.BodyHandlers.discarding());
                    if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Builds the full command line arguments list to launch the server process.
     */
    List<String> buildCommand() {
        String home = System.getProperty("smile.home", ".");
        Path quarkusJar = findQuarkusJar(home);

        List<String> command = new ArrayList<>();
        command.add(javaExecutable());

        // Mandatory JVM flags required for Panama FFM and native access
        command.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
        command.add("--add-opens=java.base/java.nio=ALL-UNNAMED");
        command.add("--enable-native-access=ALL-UNNAMED");

        // Forward native library paths if configured in parent JVM
        String ortProp = System.getProperty("onnxruntime.native.path");
        if (ortProp != null && !ortProp.isBlank() && !systemProperties.containsKey("onnxruntime.native.path")) {
            command.add("-Donnxruntime.native.path=" + ortProp);
        }
        String genaiProp = System.getProperty("onnxruntime-genai.native.path");
        if (genaiProp != null && !genaiProp.isBlank() && !systemProperties.containsKey("onnxruntime-genai.native.path")) {
            command.add("-Donnxruntime-genai.native.path=" + genaiProp);
        }

        // Custom JVM arguments (-J)
        if (jvmArgs != null) {
            for (String arg : jvmArgs) {
                command.add(arg.startsWith("-J") ? arg.substring(2) : arg);
            }
        }

        // Server & Network
        if (host != null && !host.isBlank()) {
            command.add("-Dquarkus.http.host=" + host);
        }
        if (port > 0) {
            command.add("-Dquarkus.http.port=" + port);
        }
        if (logLevel != null && !logLevel.isBlank()) {
            command.add("-Dquarkus.log.level=" + logLevel);
        }

        // Model bindings
        String resolvedSml = smlModel;
        String resolvedOnnx = onnxModel;
        String resolvedChat = chatModel;

        if (model != null && !model.isBlank()) {
            Path p = Path.of(model);
            if (model.endsWith(".onnx")) {
                if (resolvedOnnx == null) resolvedOnnx = model;
            } else if (model.endsWith(".sml")) {
                if (resolvedSml == null) resolvedSml = model;
            } else if (!Files.exists(p) && model.contains("/")) {
                // Hugging Face repository ID (e.g. microsoft/Phi-4-mini-instruct-onnx)
                if (resolvedChat == null) resolvedChat = model;
            } else if (Files.isDirectory(p) && Files.isRegularFile(p.resolve("genai_config.json"))) {
                // GenAI model directory
                if (resolvedChat == null) resolvedChat = model;
            } else {
                if (resolvedSml == null) resolvedSml = model;
                if (resolvedOnnx == null) resolvedOnnx = model;
            }
        }

        if (resolvedSml != null && !resolvedSml.isBlank()) {
            command.add("-Dsmile.serve.model=" + resolvedSml);
        }
        if (resolvedOnnx != null && !resolvedOnnx.isBlank()) {
            command.add("-Dsmile.onnx.model=" + resolvedOnnx);
        }
        if (resolvedChat != null && !resolvedChat.isBlank()) {
            command.add("-Dsmile.chat.model=" + resolvedChat);
        }

        // Chat & Hardware Execution
        if (devices != null && !devices.isBlank()) {
            command.add("-Dsmile.chat.devices=" + devices);
        }
        if (tensorParallelSize != null && tensorParallelSize > 0) {
            command.add("-Dsmile.chat.tensor-parallel-size=" + tensorParallelSize);
        }
        if (maxBatchSize != null && maxBatchSize > 0) {
            command.add("-Dsmile.chat.max-batch-size=" + maxBatchSize);
        }
        if (maxDecodeBatch != null && maxDecodeBatch >= 0) {
            command.add("-Dsmile.chat.max-decode-batch=" + maxDecodeBatch);
        }
        if (maxSeqLen != null && maxSeqLen >= 0) {
            command.add("-Dsmile.chat.max-seq-len=" + maxSeqLen);
        }
        if (prefillBudget != null && prefillBudget > 0) {
            command.add("-Dsmile.chat.prefill-token-budget=" + prefillBudget);
        }
        if (modelLoaderThreads != null && modelLoaderThreads >= 0) {
            command.add("-Dsmile.chat.model-loader-threads=" + modelLoaderThreads);
        }
        if (memFractionStatic != null && memFractionStatic > 0) {
            command.add("-Dsmile.chat.mem-fraction-static=" + memFractionStatic);
        }
        if (attentionBackend != null && !attentionBackend.isBlank()) {
            command.add("-Dsmile.chat.attention-backend=" + attentionBackend);
        }
        if (quantization != null && !quantization.isBlank()) {
            command.add("-Dsmile.chat.quantization=" + quantization);
        }
        if (speculative != null) {
            command.add("-Dsmile.chat.speculative=" + speculative);
        }
        if (speculativeTokens != null && speculativeTokens >= 0) {
            command.add("-Dsmile.chat.speculative-tokens=" + speculativeTokens);
        }
        if (speculativeConcurrency != null && speculativeConcurrency >= 0) {
            command.add("-Dsmile.chat.speculative-max-concurrency=" + speculativeConcurrency);
        }

        // KV Cache
        if (kvDtype != null && !kvDtype.isBlank()) {
            command.add("-Dsmile.chat.kv-cache.dtype=" + kvDtype);
        }
        if (kvPageSize != null && kvPageSize > 0) {
            command.add("-Dsmile.chat.kv-cache.page-size=" + kvPageSize);
        }
        if (prefixReuse != null) {
            command.add("-Dsmile.chat.kv-cache.prefix-reuse=" + prefixReuse);
        }

        // ONNX Runtime GenAI fallback
        if (oga != null) {
            command.add("-Dsmile.chat.oga.enabled=" + oga);
        }
        if (ogaProvider != null && !ogaProvider.isBlank()) {
            command.add("-Dsmile.chat.oga.provider=" + ogaProvider);
        }
        if (ogaPrecision != null && !ogaPrecision.isBlank()) {
            command.add("-Dsmile.chat.oga.precision=" + ogaPrecision);
        }

        // Custom system properties (-D)
        if (systemProperties != null) {
            for (var entry : systemProperties.entrySet()) {
                if (entry.getValue() == null || entry.getValue().isEmpty()) {
                    command.add("-D" + entry.getKey());
                } else {
                    command.add("-D" + entry.getKey() + "=" + entry.getValue());
                }
            }
        }

        // Entry point JAR
        command.add("-jar");
        command.add(quarkusJar.toString());

        return command;
    }

    /**
     * Returns the {@code java} executable of the current JVM.
     *
     * @return the path to the java executable, or {@code "java"} as a fallback.
     */
    public static String javaExecutable() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isBlank()) {
            boolean isWindows = System.getProperty("os.name", "").toLowerCase().contains("win");
            Path javaBin = Path.of(javaHome, "bin", isWindows ? "java.exe" : "java");
            if (Files.isExecutable(javaBin)) {
                return javaBin.toString();
            }
        }
        return "java";
    }

    /**
     * Locates the SMILE Serve Quarkus runner JAR under {@code $SMILE_HOME}.
     *
     * @param home the SMILE home directory.
     * @return the resolved JAR path (which may not exist).
     */
    public static Path findQuarkusJar(String home) {
        Path homePath = (home != null && !home.isBlank()) ? Path.of(home) : Path.of(".");
        Path[] candidates = {
                homePath.resolve("serve").resolve("quarkus-run.jar"),
                homePath.resolve("serve").resolve("build").resolve("quarkus-app").resolve("quarkus-run.jar"),
                homePath.resolve("build").resolve("quarkus-app").resolve("quarkus-run.jar")
        };
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath().normalize();
            }
        }
        return homePath.resolve("serve").resolve("quarkus-run.jar").toAbsolutePath().normalize();
    }
}
