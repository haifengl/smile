/*
 * Copyright (c) 2026 Haifeng Li. All rights reserved.
 *
 * SPDX-License-Identifier: BUSL-1.1
 */
package smile.shell;

import java.util.List;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the {@code smile chat} CLI command options and command-line assembly.
 */
public class ChatTest {

    @Test
    public void testDefaultBuildCommand() {
        Chat chat = new Chat();
        new CommandLine(chat).parseArgs();
        List<String> command = chat.buildCommand();
        assertTrue(command.contains("-Dquarkus.profile=local"));
        assertTrue(command.contains("-Dquarkus.http.host=localhost"));
        assertTrue(command.contains("-Dquarkus.http.port=8080"));
        assertTrue(command.contains("-Dsmile.chat.upstream.url=http://127.0.0.1:8888"));
        assertTrue(command.contains("-jar"));
    }

    @Test
    public void testCustomUpstreamProfileAndDatabaseOptions() {
        Chat chat = new Chat();
        new CommandLine(chat).parseArgs(
                "--upstream", "http://serve:8080",
                "--upstream-api-key", "sk-test",
                "--host", "0.0.0.0",
                "-p", "9000",
                "--profile", "prod",
                "--data-dir", "/var/lib/smile",
                "--db-url", "jdbc:postgresql://pg:5432/smile_serve",
                "--db-kind", "postgresql",
                "--blob-path", "/data/blob",
                "--no-allow-online-update",
                "-J-Xmx2g",
                "-Dsmile.auth.google.client-id=gid"
        );
        List<String> command = chat.buildCommand();
        assertTrue(command.contains("-Dsmile.chat.upstream.url=http://serve:8080"));
        assertTrue(command.contains("-Dsmile.chat.upstream.api-key=sk-test"));
        assertTrue(command.contains("-Dquarkus.http.host=0.0.0.0"));
        assertTrue(command.contains("-Dquarkus.http.port=9000"));
        assertTrue(command.contains("-Dquarkus.profile=prod"));
        assertTrue(command.contains("-Dsmile.chat.data-dir=/var/lib/smile"));
        assertTrue(command.contains("-Dquarkus.datasource.jdbc.url=jdbc:postgresql://pg:5432/smile_serve"));
        assertTrue(command.contains("-Dquarkus.datasource.db-kind=postgresql"));
        assertTrue(command.contains("-Dsmile.blob.local.path=/data/blob"));
        assertTrue(command.contains("-Dsmile.chat.upstream.allow-online-update=false"));
        assertTrue(command.contains("-Xmx2g"));
        assertTrue(command.contains("-Dsmile.auth.google.client-id=gid"));
    }

    @Test
    public void testMissingJarReportsError() throws Exception {
        Chat chat = new Chat();
        String prevHome = System.getProperty("smile.home");
        try {
            System.setProperty("smile.home", "non-existent-chat-home-12345");
            assertEquals(1, chat.call());
        } finally {
            if (prevHome != null) {
                System.setProperty("smile.home", prevHome);
            } else {
                System.clearProperty("smile.home");
            }
        }
    }
}
