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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

/**
 * Starts the SMILE Chat web/mobile AI application microservice ({@code smile-chat})
 * with conversation history, authentication, multimedia attachments, and optional
 * server-side Kirin assistant proxying to an upstream inference server ({@code smile-serve}
 * or any OpenAI-compatible backend).
 *
 * @author Haifeng Li
 */
@Command(name = "smile chat", versionProvider = VersionProvider.class,
        description = "Start SMILE Chat web/mobile app fronting an upstream inference server.",
        mixinStandardHelpOptions = true)
public class Chat implements Callable<Integer> {

    @Option(names = {"-u", "--upstream"}, paramLabel = "<url>",
            description = "Upstream inference server base URL (default: http://127.0.0.1:8888).")
    String upstreamUrl = "http://127.0.0.1:8888";

    @Option(names = {"--upstream-api-key"}, paramLabel = "<key>",
            description = "Optional static Bearer API key for the upstream inference server.")
    String upstreamApiKey;

    @Option(names = {"--host"}, description = "Network interface the chat server binds to (default: localhost).")
    String host = "localhost";

    @Option(names = {"-p", "--port"}, description = "HTTP listen port (default: 8080).")
    int port = 8080;

    @Option(names = {"--profile"}, description = "Quarkus profile: local (embedded H2) or prod (PostgreSQL).")
    String profile = "local";

    @Option(names = {"--data-dir"}, paramLabel = "<dir>",
            description = "Directory for local H2 database and blob storage (default: ./data).")
    String dataDir;

    @Option(names = {"--db-url"}, description = "JDBC connection URL for conversation history database.")
    String dbUrl;

    @Option(names = {"--db-kind"}, description = "Database backend kind (h2 or postgresql).")
    String dbKind;

    @Option(names = {"--blob-path"}, description = "Local directory for multimedia blob storage.")
    String blobPath;

    @Option(names = {"--allow-online-update"}, negatable = true,
            description = "Allow proxying POST /v1/smile/*/update online model updates (default: true).")
    Boolean allowOnlineUpdate;

    @Option(names = {"--log-level"}, description = "Log level (default: INFO).")
    String logLevel = "INFO";

    @Option(names = {"-D"}, mapFallbackValue = "",
            description = "Set a system property in the chat server process (-Dkey=value).")
    Map<String, String> systemProperties = new LinkedHashMap<>();

    @Option(names = {"-J", "--jvm-arg"},
            description = "Pass an option to the JVM (e.g. -J-Xmx2g).")
    List<String> jvmArgs = new ArrayList<>();

    @Override
    public Integer call() throws Exception {
        String home = System.getProperty("smile.home", ".");
        Path jar = findQuarkusJar(home);
        if (!Files.isRegularFile(jar)) {
            System.err.println("Error: SMILE Chat runner JAR not found at " + jar);
            System.err.println("Please build SMILE Chat first (e.g. ./gradlew :chat:build).");
            return 1;
        }

        List<String> command = buildCommand();
        var process = new ProcessBuilder(command).inheritIO().start();
        Thread shutdownHook = new Thread(() -> {
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    process.destroyForcibly();
                    Thread.currentThread().interrupt();
                }
            }
        }, "chat-launcher-shutdown");
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch (IllegalStateException ignored) {
        }
        try {
            return process.waitFor();
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
            }
        }
    }

    /**
     * Builds the full command line arguments list to launch {@code smile-chat}.
     */
    List<String> buildCommand() {
        String home = System.getProperty("smile.home", ".");
        Path quarkusJar = findQuarkusJar(home);

        List<String> command = new ArrayList<>();
        command.add(Serve.javaExecutable());
        command.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
        command.add("--add-opens=java.base/java.nio=ALL-UNNAMED");

        if (jvmArgs != null) {
            for (String arg : jvmArgs) {
                command.add(arg.startsWith("-J") ? arg.substring(2) : arg);
            }
        }

        if (profile != null && !profile.isBlank()) {
            command.add("-Dquarkus.profile=" + profile);
        }
        if (host != null && !host.isBlank()) {
            command.add("-Dquarkus.http.host=" + host);
        }
        if (port > 0) {
            command.add("-Dquarkus.http.port=" + port);
        }
        if (logLevel != null && !logLevel.isBlank()) {
            command.add("-Dquarkus.log.level=" + logLevel);
        }
        if (upstreamUrl != null && !upstreamUrl.isBlank()) {
            command.add("-Dsmile.chat.upstream.url=" + upstreamUrl);
        }
        if (upstreamApiKey != null && !upstreamApiKey.isBlank()) {
            command.add("-Dsmile.chat.upstream.api-key=" + upstreamApiKey);
        }
        if (allowOnlineUpdate != null) {
            command.add("-Dsmile.chat.upstream.allow-online-update=" + allowOnlineUpdate);
        }
        if (dataDir != null && !dataDir.isBlank()) {
            command.add("-Dsmile.chat.data-dir=" + dataDir);
        }
        if (dbUrl != null && !dbUrl.isBlank()) {
            command.add("-Dquarkus.datasource.jdbc.url=" + dbUrl);
        }
        if (dbKind != null && !dbKind.isBlank()) {
            command.add("-Dquarkus.datasource.db-kind=" + dbKind);
        }
        if (blobPath != null && !blobPath.isBlank()) {
            command.add("-Dsmile.blob.local.path=" + blobPath);
        }

        if (systemProperties != null) {
            for (var entry : systemProperties.entrySet()) {
                if (entry.getValue() == null || entry.getValue().isEmpty()) {
                    command.add("-D" + entry.getKey());
                } else {
                    command.add("-D" + entry.getKey() + "=" + entry.getValue());
                }
            }
        }

        command.add("-jar");
        command.add(quarkusJar.toString());
        return command;
    }

    /**
     * Locates the SMILE Chat Quarkus runner JAR under {@code $SMILE_HOME}.
     *
     * @param home the SMILE home directory.
     * @return the resolved JAR path (which may not exist).
     */
    public static Path findQuarkusJar(String home) {
        Path homePath = (home != null && !home.isBlank()) ? Path.of(home) : Path.of(".");
        Path[] candidates = {
                homePath.resolve("chat").resolve("quarkus-run.jar"),
                homePath.resolve("chat").resolve("build").resolve("quarkus-app").resolve("quarkus-run.jar"),
                homePath.resolve("build").resolve("quarkus-app").resolve("quarkus-run.jar")
        };
        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath().normalize();
            }
        }
        return candidates[0].toAbsolutePath().normalize();
    }
}
