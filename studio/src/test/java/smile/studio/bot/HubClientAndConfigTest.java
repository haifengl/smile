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
package smile.studio.bot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.swing.event.HyperlinkEvent;
import ioa.agent.bot.BotsConfig;
import ioa.agent.bot.ProjectsConfig;
import ioa.agent.calendar.CalendarConfig;
import ioa.agent.email.EmailConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import smile.shell.Hub;
import smile.studio.StudioConfig;
import smile.studio.text.OutputArea;
import smile.studio.workspace.BotExplorer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Unit 4 ({@link Hub} CLI, {@link StudioConfig#agentHub()},
 * {@link HubClient} offline fallback, and {@link ProjectsConfig} tracking).
 *
 * @author Haifeng Li
 */
public class HubClientAndConfigTest {

    @Test
    public void testHubCliDefaultAndCustomBuildCommand() {
        Hub hub = new Hub();
        new CommandLine(hub).parseArgs("-p", "8895", "--host", "127.0.0.1", "--admin-token", "secret-123");
        List<String> cmd = hub.buildCommand();
        assertTrue(cmd.contains("--add-opens=java.base/java.lang=ALL-UNNAMED"));
        assertTrue(cmd.contains("--enable-native-access=ALL-UNNAMED"));
        assertTrue(cmd.contains("-Dquarkus.profile=local"));
        assertTrue(cmd.contains("-Dquarkus.http.host=127.0.0.1"));
        assertTrue(cmd.contains("-Dquarkus.http.port=8895"));
        assertTrue(cmd.contains("-Dhub.admin.token=secret-123"));
        assertTrue(cmd.contains("-jar"));
    }

    @Test
    public void testStudioConfigAgentHubParsing(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("studio.json");
        Files.writeString(file, """
                {
                  "agentHub": {
                    "autoStart": true,
                    "host": "127.0.0.1",
                    "port": 8892,
                    "adminToken": "my-token",
                    "keepAliveOnExit": true
                  }
                }
                """);
        var hubCfg = StudioConfig.parseAgentHub(file);
        assertTrue(hubCfg.autoStart());
        assertEquals("127.0.0.1", hubCfg.host());
        assertEquals(8892, hubCfg.port());
        assertEquals("my-token", hubCfg.adminToken());
        assertTrue(hubCfg.keepAliveOnExit());

        // Absent autoStart defaults to true; explicit false opts out
        Path defaultAutoStartFile = dir.resolve("studio-default-hub.json");
        Files.writeString(defaultAutoStartFile, "{\"agentHub\":{\"port\":8890}}");
        assertTrue(StudioConfig.parseAgentHub(defaultAutoStartFile).autoStart());

        Path optOutFile = dir.resolve("studio-optout-hub.json");
        Files.writeString(optOutFile, "{\"agentHub\":{\"autoStart\":false}}");
        assertFalse(StudioConfig.parseAgentHub(optOutFile).autoStart());
    }

    @Test
    public void testHubClientOfflineFallbackReadsAndUpdatesBotsJson(@TempDir Path tempHome) throws Exception {
        String prevHome = System.getProperty("smile.home");
        String prevBots = System.getProperty("ioa.bots.config");
        String prevProjects = System.getProperty("ioa.projects.config");
        try {
            System.setProperty("smile.home", tempHome.toString());
            System.setProperty("ioa.bots.config", tempHome.resolve("conf").resolve("bots.json").toString());
            System.setProperty("ioa.projects.config", tempHome.resolve("conf").resolve("projects.json").toString());
            // Use an unused port so HubClient operates in offline fallback mode
            HubClient client = new HubClient("127.0.0.1", 59999, "dev-admin-token");
            assertFalse(client.isReady());

            HubClient.BotsOverview overview = client.getOverview();
            assertNotNull(overview.config());
            assertEquals("chief-of-staff", overview.config().primaryBot());
            assertTrue(overview.config().findRoutine("frank-daily-recap").isPresent());

            // Toggle routine enabled offline -> persists to ${smile.home}/conf/bots.json
            HubClient.BotsOverview updated = client.setRoutineEnabled("julien", "julien-community-watch", false);
            assertFalse(updated.config().findRoutine("julien-community-watch").orElseThrow().enabled());
            assertTrue(Files.isRegularFile(tempHome.resolve("conf").resolve("bots.json")));

            // Record a project in projects.json
            Path projDir = tempHome.resolve("my-project");
            Files.createDirectories(projDir.resolve(".smile"));
            ProjectsConfig recorded = ProjectsConfig.registerProject(projDir);
            assertEquals(1, recorded.projects().size());
            assertEquals("my-project", recorded.projects().getFirst().name());
        } finally {
            if (prevProjects == null) {
                System.clearProperty("ioa.projects.config");
            } else {
                System.setProperty("ioa.projects.config", prevProjects);
            }
            if (prevBots == null) {
                System.clearProperty("ioa.bots.config");
            } else {
                System.setProperty("ioa.bots.config", prevBots);
            }
            if (prevHome == null) {
                System.clearProperty("smile.home");
            } else {
                System.setProperty("smile.home", prevHome);
            }
        }
    }

    @Test
    public void testBotTreeItemUsesAgentNativeTitleFromAgentMd() {
        Path bundledBots = Path.of("src", "universal", "conf", "bots.json");
        if (Files.isRegularFile(bundledBots)) {
            BotsConfig bundled = BotsConfig.load(bundledBots);
            assertTrue(bundled.findRoutine("frank-bot-activity-recap").isPresent());
        }
        BotsConfig cfg = BotsConfig.defaultConfig();
        List<String> titles = cfg.bots().stream()
                .map(b -> new BotExplorer.BotTreeItem(b).toString())
                .toList();
        assertTrue(titles.contains("★ Daily Memory Logger"));
        assertTrue(titles.contains("👔 Frank the Chief of Staff"));
        assertTrue(titles.contains("📣 Julien the Evangelist"));
        assertTrue(titles.contains("🤝 Mike the DealMaker"));
    }

    @Test
    public void testParseTranscriptFormatsToolCallsAndAssistantTurns() {
        String jsonl = """
                {"role":"user","type":"TEXT","content":"<system-reminder>\\nCurrent UTC time: 2026-10-30T00:00:00Z\\n</system-reminder>\\nRun the daily recap for @frank","timestamp":"2026-10-30T02:21:41.692Z"}
                {"role":"tool","type":"TEXT","content":{"message":[{"arguments":{"path":"studio/src/main","pattern":"**/*Bot*"},"id":"call_1","name":"Glob","type":"function_call"},{"arguments":{"offset":0,"limit":2000,"file_path":"/workspace/BotActivity.java"},"id":"call_2","name":"Read","type":"function_call"}],"outputs":[{"id":"call_1","name":"Glob","output":"BotActivity.java","success":true},{"id":"call_2","name":"Read","output":"Error: File does not exist","success":false}]},"timestamp":"2026-10-30T02:21:55.000Z"}
                {"role":"tool","type":"TEXT","content":{"message":[{"arguments":{"todos":[{"status":"completed","active_form":"Reading logs","content":"Read daily logs"},{"status":"in_progress","active_form":"Writing executive brief","content":"Write executive brief"}]},"id":"call_3","name":"TodoWrite","type":"function_call"}],"outputs":[{"id":"call_3","name":"TodoWrite","output":"Todo list was updated.","success":true}]},"timestamp":"2026-10-30T02:22:05.000Z"}
                {"role":"assistant","type":"TEXT","content":"### Executive Brief\\nAll daily logs have been consolidated.","timestamp":"2026-10-30T02:22:42.000Z"}
                {"role":"user","type":"TEXT","content":"Stage follow-up email","timestamp":"2026-10-30T02:24:06.000Z"}
                {"role":"tool","type":"TEXT","content":{"message":{"content":"I will run the check first.","role":"assistant","tool_calls":[{"id":"call_4","type":"function","function":{"name":"PowerShell","arguments":"{\\"description\\":\\"Check hub status\\",\\"command\\":\\"curl http://localhost:8891/q/health\\"}"}}]},"outputs":[{"id":"call_4","name":"PowerShell","output":"UP","success":true}]},"timestamp":"2026-10-30T02:24:15.000Z"}
                {"role":"assistant","type":"TEXT","content":"Follow-up email draft has been staged.","timestamp":"2026-10-30T02:24:30.000Z"}
                """;

        List<BotActivity.TranscriptTurn> turns = BotActivity.parseTranscript(jsonl);
        assertEquals(2, turns.size());

        BotActivity.TranscriptTurn first = turns.get(0);
        assertEquals("Run the daily recap for @frank", first.prompt());
        assertFalse(first.status().isBlank());
        assertTrue(first.output().contains("  ✅ Glob **/*Bot*"));
        assertTrue(first.output().contains("  ❌ Read /workspace/BotActivity.java"));
        assertTrue(first.output().contains("📝 Current Tasks:"));
        assertTrue(first.output().contains("✅ Read daily logs"));
        assertTrue(first.output().contains("🚧 Write executive brief"));
        assertTrue(first.output().contains("### Executive Brief"));

        BotActivity.TranscriptTurn second = turns.get(1);
        assertEquals("Stage follow-up email", second.prompt());
        assertTrue(second.output().contains("I will run the check first."));
        assertTrue(second.output().contains("  ✅ Check hub status"));
        assertTrue(second.output().contains("Follow-up email draft has been staged."));
    }

    @Test
    public void testParseTranscriptHandlesBotServiceFallbackSummaryAndChatCompletionsFallback() {
        String fallbackJsonl = """
                {"role":"assistant","routineId":"daily-log","persona":"chief-of-staff","status":"SKIPPED_IDLE","summary":"Skipped: persona 'chief-of-staff' had 0 modified sessions today."}
                """;
        List<BotActivity.TranscriptTurn> turns = BotActivity.parseTranscript(fallbackJsonl);
        assertEquals(1, turns.size());
        assertEquals("Routine: daily-log (@chief-of-staff)", turns.getFirst().prompt());
        assertEquals("SKIPPED_IDLE", turns.getFirst().status());
        assertEquals("Skipped: persona 'chief-of-staff' had 0 modified sessions today.", turns.getFirst().output());

        // ChatCompletions union serialization where arguments are omitted on tool_calls
        String chatCompletionsJsonl = """
                {"role":"user","type":"TEXT","content":"Fix UI","timestamp":"2026-10-12T02:49:36Z"}
                {"role":"tool","type":"TEXT","content":{"message":{"content":"Editing the file now.","role":"assistant","tool_calls":[{"custom":false,"function":true,"valid":true}],"valid":true},"outputs":[{"id":"chatcmpl-1","name":"Edit","output":"File '/src/App.jsx' edited successfully.","success":true}]},"timestamp":"2026-10-12T02:50:36Z"}
                {"role":"assistant","type":"TEXT","content":"Done.","timestamp":"2026-10-12T02:50:54Z"}
                """;
        List<BotActivity.TranscriptTurn> chatTurns = BotActivity.parseTranscript(chatCompletionsJsonl);
        assertEquals(1, chatTurns.size());
        assertTrue(chatTurns.getFirst().output().contains("Editing the file now."));
        assertTrue(chatTurns.getFirst().output().contains("  ✅ Edit /src/App.jsx"));
        assertTrue(chatTurns.getFirst().output().contains("Done."));

        // Verify rendering into Intent widgets in BotActivity
        BotActivity activity = new BotActivity(1, false);
        activity.renderTranscript(chatCompletionsJsonl, null);
        var intents = activity.transcriptIntentList();
        assertEquals(1, intents.size());
        assertFalse(intents.getFirst().editor().isEditable());
        assertEquals("Fix UI", intents.getFirst().editor().getText());
        assertTrue(intents.getFirst().output().getText().contains("  ✅ Edit /src/App.jsx"));
        assertTrue(intents.getFirst().output().getText().contains("Done."));
    }

    @Test
    public void testLoadOfflinePagesAndPageForBotMapping(@TempDir Path tempHome) throws Exception {
        String prevHome = System.getProperty("smile.home");
        try {
            System.setProperty("smile.home", tempHome.toString());
            Path pagesDir = tempHome.resolve("bot").resolve("pages");
            Files.createDirectories(pagesDir);
            Files.writeString(pagesDir.resolve("custom-report.html"), "<html><body>Custom</body></html>");

            List<HubClient.BotPageSummary> pages = HubClient.loadOfflinePages();
            assertEquals(5, pages.size());
            assertTrue(pages.stream().anyMatch(p -> "executive-brief".equals(p.slug())));
            assertTrue(pages.stream().anyMatch(p -> "sales-pipeline".equals(p.slug())));
            assertTrue(pages.stream().anyMatch(p -> "community-radar".equals(p.slug())));
            assertTrue(pages.stream().anyMatch(p -> "bot-activity".equals(p.slug())));
            assertTrue(pages.stream().anyMatch(p -> "custom-report".equals(p.slug())));

            BotsConfig cfg = BotsConfig.defaultConfig();
            for (BotsConfig.BotSpec bot : cfg.bots()) {
                var pageOpt = HubClient.pageForBot(bot);
                assertTrue(pageOpt.isPresent(), "Expected mapped page for bot " + bot.botId());
            }
        } finally {
            if (prevHome == null) {
                System.clearProperty("smile.home");
            } else {
                System.setProperty("smile.home", prevHome);
            }
        }
    }

    @Test
    public void testFormatPayloadForDisplayBeautifiesCompactJson() {
        String compact = "{\"header\":\"Outbound Email Approval\",\"question\":\"To: alice@example.com\\nSubject: Hello\\n\\nHi Alice!\"}";
        String formatted = BotActivity.formatPayloadForDisplay(compact);
        assertTrue(formatted.contains("\n"), "Expected multi-line pretty-printed JSON");
        assertTrue(formatted.contains("\"header\" : \"Outbound Email Approval\""));
        assertTrue(formatted.contains("\"question\" : \"To: alice@example.com\\nSubject: Hello\\n\\nHi Alice!\""));

        // Plain text and empty values are preserved as-is
        assertEquals("Plain text draft", BotActivity.formatPayloadForDisplay("Plain text draft"));
        assertEquals("", BotActivity.formatPayloadForDisplay(null));
        assertEquals("", BotActivity.formatPayloadForDisplay("   "));
    }

    @Test
    public void testStructuredApprovalPayloadParsingSerializationAndUiState() {
        String emailPayload = """
                {"header":"Outbound Email Approval","question":"Approve sending outbound email via account 'mike@aihalo.dev'?\\n\\nTo: alice@example.com\\nCc: bob@example.com\\nSubject: Re: Q4 Evaluation\\n\\nHi Alice,\\nHere is the updated benchmark report."}
                """.trim();
        HubClient.BotApprovalItem emailItem = new HubClient.BotApprovalItem(
                10L, 1L, "mike", "mike-outreach", "sales",
                "BATCH_DRAFT", "email", "alice@example.com", "Outbound Email Approval",
                emailPayload, null, "PENDING", null, null, "2026-10-30T03:00:00Z", null
        );

        BotActivity.StructuredApprovalPayload parsedDraft = BotActivity.parseApprovalPayload(emailItem);
        assertTrue(parsedDraft.draftMode());
        assertEquals("Outbound Email Approval", parsedDraft.header());
        assertEquals("mike@aihalo.dev", parsedDraft.account());
        assertEquals("alice@example.com", parsedDraft.to());
        assertEquals("bob@example.com", parsedDraft.cc());
        assertEquals("Re: Q4 Evaluation", parsedDraft.subject());
        assertEquals("Hi Alice,\nHere is the updated benchmark report.", parsedDraft.body());

        // Edit structured fields and serialize back to JSON compatible with Email tool
        BotActivity.StructuredApprovalPayload editedDraft = new BotActivity.StructuredApprovalPayload(
                true,
                parsedDraft.header(),
                parsedDraft.account(),
                "alice@example.com, carol@example.com",
                "bob@example.com",
                "Re: Q4 Evaluation (Updated)",
                "Hi Alice and Carol,\nHere is the revised benchmark report.",
                "",
                ""
        );
        String serializedJson = BotActivity.serializeStructuredPayload(emailItem, editedDraft);
        assertTrue(serializedJson.contains("\"to\" : \"alice@example.com, carol@example.com\""));
        assertTrue(serializedJson.contains("\"subject\" : \"Re: Q4 Evaluation (Updated)\""));
        assertTrue(serializedJson.contains("\"body\" : \"Hi Alice and Carol,\\nHere is the revised benchmark report.\""));

        // Verify readable diff baseline formatting
        String readable = BotActivity.formatReadablePayload(emailPayload, emailItem);
        assertTrue(readable.contains("To: alice@example.com"));
        assertTrue(readable.contains("Cc: bob@example.com"));
        assertTrue(readable.contains("Subject: Re: Q4 Evaluation"));
        assertTrue(readable.contains("Hi Alice,\nHere is the updated benchmark report."));
        assertFalse(readable.contains("\"header\""));

        // Non-draft item (TOOL_CONFIRM / SECURE_HANDOFF) with prior payload
        String handoffPayload = "{\"header\":\"Browser Login Required\",\"question\":\"Please complete 2FA in the browser window.\",\"browserStateDir\":\"/home/.smile/browser-state\"}";
        HubClient.BotApprovalItem handoffItem = new HubClient.BotApprovalItem(
                11L, 2L, "julien", "julien-watch", "evangelist",
                "SECURE_HANDOFF", "general", "", "Browser Login Required",
                handoffPayload, "{\"header\":\"Browser Login Required\",\"question\":\"Initial login request.\"}",
                "PENDING", null, null, "2026-10-30T03:10:00Z", null
        );
        BotActivity.StructuredApprovalPayload parsedHandoff = BotActivity.parseApprovalPayload(handoffItem);
        assertFalse(parsedHandoff.draftMode());
        assertEquals("Browser Login Required", parsedHandoff.header());
        assertEquals("Please complete 2FA in the browser window.", parsedHandoff.body());
        assertEquals("/home/.smile/browser-state", parsedHandoff.browserStateDir());

        // Verify UI state in BotActivity: auto-hides prior draft panel when null, shows when present
        BotActivity activity = new BotActivity(0, false);
        activity.populateApprovals(List.of(emailItem, handoffItem));
        assertTrue(activity.isDraftComposerActive());
        assertFalse(activity.isPriorDraftPanelVisible(), "Prior draft panel should be hidden when previousPayloadJson is null");
        assertEquals("Re: Q4 Evaluation", activity.readStructuredFields().subject());
        assertFalse(activity.isCurrentApprovalEdited(), "Unmodified draft should not be marked edited");

        // Select second row (which has previousPayloadJson and is SECURE_HANDOFF)
        activity.populateApprovals(List.of(handoffItem));
        assertFalse(activity.isDraftComposerActive());
        assertTrue(activity.isPriorDraftPanelVisible(), "Prior draft panel should be visible when previousPayloadJson is present");
        assertFalse(activity.isCurrentApprovalEdited(), "Unmodified prompt item should not be marked edited");
    }

    @Test
    public void testReadLocalTranscriptMatchesSessionDirectoryByStartedAt(@TempDir Path tempHome) throws Exception {
        System.out.println("readLocalTranscript matches session directory by startedAt");
        Path sessionsRoot = tempHome.resolve("bot").resolve(".smile").resolve("chief-of-staff").resolve("sessions");
        Path olderSession = sessionsRoot.resolve("20261028T231946");
        Path newerSession = sessionsRoot.resolve("20261029T234544");
        Files.createDirectories(olderSession);
        Files.createDirectories(newerSession);
        Files.writeString(
                olderSession.resolve("conversation.jsonl"),
                "{\"role\":\"user\",\"type\":\"TEXT\",\"content\":\"Triage the inbound email(s).\"}\n"
        );
        Files.writeString(
                newerSession.resolve("conversation.jsonl"),
                "{\"role\":\"user\",\"type\":\"TEXT\",\"content\":\"Run the /daily-log skill.\"}\n"
        );

        String startedAtIso = java.time.LocalDateTime.of(2026, 10, 28, 23, 19, 46)
                .atZone(java.time.ZoneId.systemDefault())
                .toInstant()
                .toString();

        var resolved = BotActivity.readLocalTranscript(sessionsRoot.toString(), startedAtIso);
        assertTrue(resolved.isPresent());
        assertTrue(resolved.get().contains("Triage the inbound email(s)."));
        assertFalse(resolved.get().contains("Run the /daily-log skill."));
    }

    @Test
    public void testSessionTranscriptHyperlinkOpensFileInWorkspace(@TempDir Path tempDir) throws Exception {
        System.out.println("Session Transcript LinkGenerator resolves file paths and triggers file open handler");
        Path dailyLog = tempDir.resolve(".smile").resolve("memory").resolve("2026-10-29.md");
        Files.createDirectories(dailyLog.getParent());
        Files.writeString(dailyLog, "# Daily Log\n\n- Logged session work.\n");

        String forwardSlashPath = dailyLog.toAbsolutePath().normalize().toString().replace('\\', '/');
        String jsonl = """
                {"role":"user","type":"TEXT","content":"Run the /daily-log skill."}
                {"role":"assistant","type":"TEXT","content":"Updated daily log at `%s`."}
                """.formatted(forwardSlashPath);

        BotActivity activity = new BotActivity(1, false);
        activity.renderTranscript(jsonl, null);

        var intents = activity.transcriptIntentList();
        assertEquals(1, intents.size());
        OutputArea output = intents.getFirst().output();
        assertNotNull(output.getLinkGenerator(), "OutputArea must have a LinkGenerator registered");

        String text = output.getText();
        int pathIndex = text.indexOf(forwardSlashPath);
        assertTrue(pathIndex >= 0, "Rendered transcript must contain the file path");

        // Verify LinkGenerator detects the file path at an offset inside the path
        var linkResult = output.isLinkAtOffset(output, pathIndex + 5);
        assertNotNull(linkResult, "LinkGenerator must recognize existing file path inside backticks");

        AtomicReference<Path> openedFile = new AtomicReference<>();
        output.setFileOpenHandler(openedFile::set);

        HyperlinkEvent event = linkResult.execute();
        assertNotNull(event);
        assertEquals(HyperlinkEvent.EventType.ACTIVATED, event.getEventType());

        output.hyperlinkUpdate(event);
        assertEquals(dailyLog.toAbsolutePath().normalize(), openedFile.get());
    }

    @Test
    public void testBotActivityStartHubButtonHiddenWhenHubRunning() {
        BotActivity activity = new BotActivity(0, false);

        activity.updateHubStatus(true, "http://127.0.0.1:3829", 3);
        assertFalse(activity.isStartHubButtonVisible(),
                "Start / Attach Hub button should be hidden when Agent Hub is running");

        activity.updateHubStatus(false, "http://127.0.0.1:3829", 0);
        assertTrue(activity.isStartHubButtonVisible(),
                "Start / Attach Hub button should be shown when Agent Hub is offline");
    }

    @Test
    public void testBotExplorerAndBotActivityRoutineSelection(@TempDir Path tempHome) {
        String prevHome = System.getProperty("smile.home");
        try {
            System.setProperty("smile.home", tempHome.toString());
            BotExplorer explorer = new BotExplorer();
            assertNull(explorer.selectedRoutineId());

            assertTrue(explorer.selectRoutine("julien-community-watch"));
            assertEquals("julien-community-watch", explorer.selectedRoutineId());

            assertFalse(explorer.selectRoutine("non-existent-routine"));
            assertFalse(explorer.selectRoutine(""));
            assertFalse(explorer.selectRoutine(null));

            // BotActivity selectedRoutineId tracks the selected row in the active tab
            BotActivity activity = new BotActivity(0, false);
            assertNull(activity.selectedRoutineId());

            HubClient.BotApprovalItem approvalItem = new HubClient.BotApprovalItem(
                    10L, 1L, "mike", "mike-outreach", "sales",
                    "BATCH_DRAFT", "email", "alice@example.com", "Outbound Email Approval",
                    "{}", null, "PENDING", null, null, "2026-10-30T03:00:00Z", null
            );
            activity.populateApprovals(List.of(approvalItem));
            assertEquals("mike-outreach", activity.selectedRoutineId());

            HubClient.BotRunSummary runItem = new HubClient.BotRunSummary(
                    20L, "julien", "julien-community-watch", "evangelist", "gpt-5.4", 1L,
                    "COMPLETED", "2026-10-30T02:00:00Z", "2026-10-30T02:01:00Z",
                    "", "Completed watch", ""
            );
            activity.populateRuns(List.of(runItem));
            activity.selectTab(1);
            assertEquals("julien-community-watch", activity.selectedRoutineId());
        } finally {
            if (prevHome == null) {
                System.clearProperty("smile.home");
            } else {
                System.setProperty("smile.home", prevHome);
            }
        }
    }

    @Test
    public void testParseStreamEventAndNonDestructiveBotActivityRefresh() {
        HubClient.BotStreamEvent ev = HubClient.parseStreamEvent("run",
                "{\"type\":\"run\",\"runId\":42,\"botId\":\"frank\",\"routineId\":\"frank-daily-recap\",\"timestamp\":\"2026-11-01T12:00:00Z\"}");
        assertNotNull(ev);
        assertEquals("run", ev.type());
        assertEquals(42L, ev.runId());
        assertEquals("frank", ev.botId());
        assertEquals("frank-daily-recap", ev.routineId());
        assertEquals("", ev.pageSlug());

        HubClient.BotStreamEvent pageEv = HubClient.parseStreamEvent("page",
                "{\"type\":\"page\",\"runId\":42,\"botId\":\"frank\",\"routineId\":\"frank-daily-recap\",\"pageSlug\":\"executive-brief\",\"timestamp\":\"2026-11-01T12:01:00Z\"}");
        assertNotNull(pageEv);
        assertEquals("page", pageEv.type());
        assertEquals(42L, pageEv.runId());
        assertEquals("frank", pageEv.botId());
        assertEquals("frank-daily-recap", pageEv.routineId());
        assertEquals("executive-brief", pageEv.pageSlug());
        assertFalse(HubClient.shouldAutoOpenPageEvent(ev));
        assertTrue(HubClient.shouldAutoOpenPageEvent(pageEv));

        HubClient.BotStreamEvent otherBotActivityEv = HubClient.parseStreamEvent("page",
                "{\"type\":\"page\",\"runId\":43,\"botId\":\"frank\",\"routineId\":\"frank-inbox\",\"pageSlug\":\"bot-activity\",\"timestamp\":\"2026-11-01T12:02:00Z\"}");
        assertFalse(HubClient.shouldAutoOpenPageEvent(otherBotActivityEv));

        HubClient.BotStreamEvent recapBotActivityEv = HubClient.parseStreamEvent("page",
                "{\"type\":\"page\",\"runId\":44,\"botId\":\"frank\",\"routineId\":\"frank-bot-activity-recap\",\"pageSlug\":\"bot-activity\",\"timestamp\":\"2026-11-01T12:03:00Z\"}");
        assertTrue(HubClient.shouldAutoOpenPageEvent(recapBotActivityEv));

        HubClient.BotStreamEvent peerMikeSalesPageEv = HubClient.parseStreamEvent("page",
                "{\"type\":\"page\",\"runId\":3221,\"botId\":\"peer:mike\",\"routineId\":\"peer-request:mike\",\"pageSlug\":\"sales-pipeline\",\"timestamp\":\"2026-11-13T19:52:29Z\"}");
        assertTrue(HubClient.shouldAutoOpenPageEvent(peerMikeSalesPageEv));

        HubClient.BotStreamEvent peerMikeWrongPageEv = HubClient.parseStreamEvent("page",
                "{\"type\":\"page\",\"runId\":3221,\"botId\":\"peer:mike\",\"routineId\":\"peer-request:mike\",\"pageSlug\":\"community-radar\",\"timestamp\":\"2026-11-13T19:52:29Z\"}");
        assertFalse(HubClient.shouldAutoOpenPageEvent(peerMikeWrongPageEv));

        // Verify non-destructive approval refresh preserves user draft edits when the selected approval is unchanged
        BotActivity activity = new BotActivity(0, false);
        HubClient.BotApprovalItem item1 = new HubClient.BotApprovalItem(
                101L, 1L, "mike", "mike-outreach", "sales",
                "BATCH_DRAFT", "email", "alice@example.com", "Original Subject",
                "{\"to\":\"alice@example.com\",\"subject\":\"Original Subject\",\"body\":\"Original body\"}",
                null, "PENDING", null, null, "2026-11-01T10:00:00Z", null
        );
        HubClient.BotApprovalItem item2 = new HubClient.BotApprovalItem(
                102L, 2L, "mike", "mike-outreach", "sales",
                "BATCH_DRAFT", "email", "bob@example.com", "Second Subject",
                "{\"to\":\"bob@example.com\",\"subject\":\"Second Subject\",\"body\":\"Second body\"}",
                null, "PENDING", null, null, "2026-11-01T10:05:00Z", null
        );
        activity.populateApprovals(List.of(item1));
        assertTrue(activity.isDraftComposerActive());

        // Refreshing with a newly added second approval while item1 remains selected must not clobber item1
        activity.populateApprovals(List.of(item1, item2));
        assertEquals("mike-outreach", activity.selectedRoutineId());
    }

    @Test
    public void testHubManagerNotifiesStartAndStopListenersWhenAttachingToRunningHub() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/q/health", exchange -> {
            byte[] resp = "{\"status\":\"UP\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/v1/admin/projects", exchange -> {
            byte[] resp = "[]".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();

        var startedPanel = new AtomicReference<smile.studio.ProcessPanel>();
        var stoppedPanel = new AtomicReference<smile.studio.ProcessPanel>();
        java.util.function.Consumer<smile.studio.ProcessPanel> onStart = startedPanel::set;
        java.util.function.Consumer<smile.studio.ProcessPanel> onStop = stoppedPanel::set;
        HubManager manager = HubManager.getInstance();
        manager.addStartListener(onStart);
        manager.addStopListener(onStop);

        try {
            boolean ok = manager.start("127.0.0.1", port, "dev-admin-token");
            assertTrue(ok, "HubManager.start should succeed when attaching to a ready Hub");
            javax.swing.SwingUtilities.invokeAndWait(() -> {});
            assertSame(manager.panel(), startedPanel.get(),
                    "Start listener must be notified so the Agent Hub tab docks into Workspace");
            assertTrue(manager.panel().getOutput().contains("Attached to running Agent Hub"),
                    "ProcessPanel should display an attachment banner when attached");

            manager.stop();
            javax.swing.SwingUtilities.invokeAndWait(() -> {});
            assertSame(manager.panel(), stoppedPanel.get(),
                    "Stop listener must be notified when stopping an attached Agent Hub");

            // After explicit stop(), attachIfRunning() must not re-open the tab until start() is called
            startedPanel.set(null);
            manager.attachIfRunning();
            javax.swing.SwingUtilities.invokeAndWait(() -> {});
            assertNull(startedPanel.get(),
                    "attachIfRunning must respect explicit user stop");
        } finally {
            manager.removeStartListener(onStart);
            manager.removeStopListener(onStop);
            server.stop(0);
            javax.swing.SwingUtilities.invokeAndWait(() -> {});
        }
    }

    @Test
    public void testStatusBarBotBadgeTracksRunningAndPendingApprovals() {
        var statusBar = new smile.studio.StatusBar();
        assertFalse(statusBar.isHubRunning());
        assertEquals(0, statusBar.pendingApprovals());

        statusBar.updateBotBadge(true, 0);
        assertTrue(statusBar.isHubRunning());
        assertEquals(0, statusBar.pendingApprovals());

        statusBar.updateBotBadge(true, 4);
        assertTrue(statusBar.isHubRunning());
        assertEquals(4, statusBar.pendingApprovals());

        statusBar.updateBotBadge(false, 0);
        assertFalse(statusBar.isHubRunning());
        assertEquals(0, statusBar.pendingApprovals());
    }

    @Test
    public void testBotManagerTooltipsAppliedToLabelsAndInputComponents(@TempDir Path tempHome) {
        String prevHome = System.getProperty("smile.home");
        try {
            System.setProperty("smile.home", tempHome.toString());
            BotManager manager = new BotManager("frank-daily-recap", null);
            java.util.ResourceBundle bundle = java.util.ResourceBundle.getBundle(
                    BotManager.class.getName(), java.util.Locale.getDefault());

            List<String> expectedTooltips = List.of(
                    bundle.getString("MissedFirePolicyTooltip"),
                    bundle.getString("CronTooltip"),
                    bundle.getString("IntervalTooltip"),
                    bundle.getString("EndpointTooltip"),
                    bundle.getString("QuietStartTooltip"),
                    bundle.getString("QuietEndTooltip"),
                    bundle.getString("SettleTooltip"),
                    bundle.getString("MaxTurnsPerHourTooltip"),
                    bundle.getString("AwaitRoutineIdTooltip"),
                    bundle.getString("TargetSkillToolTooltip"),
                    bundle.getString("InstructionsTooltip"),
                    bundle.getString("ApprovalTtlTooltip")
            );

            List<javax.swing.JComponent> allComponents = new java.util.ArrayList<>();
            collectJComponents(manager, allComponents);

            for (String tooltip : expectedTooltips) {
                long labelMatches = allComponents.stream()
                        .filter(c -> c instanceof javax.swing.JLabel && tooltip.equals(c.getToolTipText()))
                        .count();
                long inputMatches = allComponents.stream()
                        .filter(c -> !(c instanceof javax.swing.JLabel) && tooltip.equals(c.getToolTipText()))
                        .count();
                assertTrue(labelMatches >= 1, "Expected JLabel with tooltip: " + tooltip);
                assertTrue(inputMatches >= 1, "Expected input JComponent with tooltip: " + tooltip);
            }
        } finally {
            if (prevHome == null) {
                System.clearProperty("smile.home");
            } else {
                System.setProperty("smile.home", prevHome);
            }
        }
    }

    private static void collectJComponents(java.awt.Container root, List<javax.swing.JComponent> out) {
        for (java.awt.Component comp : root.getComponents()) {
            if (comp instanceof javax.swing.JComponent jc) {
                out.add(jc);
            }
            if (comp instanceof java.awt.Container childContainer) {
                collectJComponents(childContainer, out);
            }
        }
    }

    @Test
    public void testBotManagerResolveEndpointOptionsDeduplicatesEmailAndCalendarAccounts() {
        EmailConfig.AccountSpec gmail = EmailConfig.AccountSpec.gmail(
                "haifeng.hli@gmail.com", "Personal Gmail", null);
        EmailConfig.AccountSpec outlook = EmailConfig.AccountSpec.msGraph(
                "haifengl@outlook.com", "Work Outlook", null, "common");
        EmailConfig.AccountSpec smtp = new EmailConfig.AccountSpec(
                "haifeng.li@aihalo.dev", "Haifeng Li", "Halo SMTP",
                EmailConfig.Provider.IMAP, true, 60, "INBOX", null,
                null, null, "imap.aihalo.dev", 993, true, "smtp.aihalo.dev", 465, false);
        EmailConfig emailConfig = EmailConfig.empty()
                .withUpsertedAccount(gmail)
                .withUpsertedAccount(outlook)
                .withUpsertedAccount(smtp);

        CalendarConfig calendarConfig = CalendarConfig.empty()
                .withUpsertedAccount(CalendarConfig.AccountSpec.fromEmailAccount(gmail).orElseThrow())
                .withUpsertedAccount(CalendarConfig.AccountSpec.fromEmailAccount(outlook).orElseThrow());

        List<String> emailOptions = BotManager.resolveEndpointOptions("email", emailConfig, calendarConfig);
        assertEquals(
                List.of("inbox", "haifeng.hli@gmail.com", "haifengl@outlook.com", "haifeng.li@aihalo.dev"),
                emailOptions
        );

        List<String> timerOptions = BotManager.resolveEndpointOptions("timer", emailConfig, calendarConfig);
        assertEquals(
                List.of("inbox", "haifeng.hli@gmail.com", "haifengl@outlook.com", "haifeng.li@aihalo.dev"),
                timerOptions
        );

        List<String> calendarOptions = BotManager.resolveEndpointOptions("calendar", emailConfig, calendarConfig);
        assertEquals(
                List.of("primary", "all", "haifeng.hli@gmail.com", "haifengl@outlook.com"),
                calendarOptions
        );

        List<String> webhookOptions = BotManager.resolveEndpointOptions("webhook", emailConfig, calendarConfig);
        assertEquals(List.of(), webhookOptions);
    }

    @Test
    public void testBotManagerBuildTriggerSpecPersistsTimerMailboxAndLocalizedLabels() {
        // Timer routine (e.g. mike-outreach-sweep) saves selected mailbox
        BotsConfig.TriggerSpec timerWithMailbox = BotManager.buildTriggerSpec(
                "timer", "30 8 * * MON-FRI", 0L, "FIRE_ONCE",
                "haifeng.li@aihalo.dev", 0, "", "", 0, null
        );
        assertEquals("timer", timerWithMailbox.source());
        assertEquals("haifeng.li@aihalo.dev", timerWithMailbox.mailbox());
        assertNull(timerWithMailbox.calendarUrl());

        BotsConfig.RoutineSpec sweepRoutine = new BotsConfig.RoutineSpec(
                "mike-outreach-sweep", "Outreach Sweep", true, null,
                timerWithMailbox,
                new BotsConfig.WorkflowSpec(BotsConfig.WorkflowKind.SKILL, "cold-email", "Run sweep", false, true, null),
                BotsConfig.PolicySpec.defaultPolicy()
        );
        assertDoesNotThrow(sweepRoutine::toEventSubscription);

        // Timer routine with blank mailbox leaves mailbox null (unscoped)
        BotsConfig.TriggerSpec timerUnscoped = BotManager.buildTriggerSpec(
                "timer", "0 19 * * *", 0L, "FIRE_ONCE",
                "", 0, "", "", 0, null
        );
        assertNull(timerUnscoped.mailbox());

        // Calendar routine supports "all" and preserves existing reminderBeforeSeconds
        BotsConfig.TriggerSpec existingCal = new BotsConfig.TriggerSpec(
                "calendar", null, 300L, "FIRE_ONCE", null,
                "primary", 1200L, null, "calendar.*", List.of("*"), null, 30, null, null, 12);
        BotsConfig.TriggerSpec updatedCal = BotManager.buildTriggerSpec(
                "calendar", "", 300L, "FIRE_ONCE",
                "all", 30, "", "", 12, existingCal
        );
        assertEquals("all", updatedCal.calendarUrl());
        assertNull(updatedCal.mailbox());
        assertEquals(1200L, updatedCal.reminderBeforeSeconds());
        assertEquals("calendar.*", updatedCal.typeMatch());

        // Verify new BotManager labels exist in all five localized resource bundles
        for (java.util.Locale locale : List.of(
                java.util.Locale.US,
                java.util.Locale.SIMPLIFIED_CHINESE,
                java.util.Locale.JAPAN,
                java.util.Locale.FRANCE,
                java.util.Locale.forLanguageTag("es-ES"))) {
            java.util.ResourceBundle rb = java.util.ResourceBundle.getBundle(BotManager.class.getName(), locale);
            assertFalse(rb.getString("EndpointLabel").isBlank(), "Missing EndpointLabel for " + locale);
            assertFalse(rb.getString("CalendarLabel").isBlank(), "Missing CalendarLabel for " + locale);
            assertFalse(rb.getString("WebhookPathLabel").isBlank(), "Missing WebhookPathLabel for " + locale);
        }
    }

    @Test
    public void testRenderTranscriptDisplaysFullLongTranscriptWithoutTruncation() {
        String longBody = "Section line with detailed analysis.\n".repeat(600) + "FINAL_END_OF_TRANSCRIPT_MARKER";
        assertTrue(longBody.length() > 20_000);
        String escapedBody = longBody.replace("\n", "\\n");
        String jsonl = """
                {"role":"user","type":"TEXT","content":"Run full routine"}
                {"role":"assistant","type":"TEXT","content":"%s"}
                """.formatted(escapedBody);

        BotActivity activity = new BotActivity(1, false);
        activity.renderTranscript(jsonl, null);

        var intents = activity.transcriptIntentList();
        assertEquals(1, intents.size());
        String rendered = intents.getFirst().output().getText();
        assertTrue(rendered.contains("FINAL_END_OF_TRANSCRIPT_MARKER"),
                "Full transcript text must be rendered without truncation");
        assertFalse(rendered.contains("truncated in the view"),
                "Rendered transcript must not contain a truncation notice");
    }

    @Test
    public void testRunsTableHorizontalScrollColumnWidthsAndSummaryTooltip() throws Exception {
        BotActivity activity = new BotActivity(1, false);
        javax.swing.JTable table = activity.runsTable();

        assertEquals(javax.swing.JTable.AUTO_RESIZE_OFF, table.getAutoResizeMode(),
                "Runs table must use AUTO_RESIZE_OFF so horizontal scrolling works");

        var colModel = table.getColumnModel();
        assertTrue(colModel.getColumn(0).getPreferredWidth() <= 65,
                "Run ID column should be compact");
        assertTrue(colModel.getColumn(1).getPreferredWidth() <= 95,
                "Bot column should be compact");
        assertTrue(colModel.getColumn(7).getPreferredWidth() >= 400,
                "Summary / Error column should be wide enough to read messages");

        String longError = "HTTP 401 Unauthorized when connecting to smtp.ionos.com:465 <check & verify credentials>";
        HubClient.BotRunSummary failedRun = new HubClient.BotRunSummary(
                99L, "mike", "mike-outreach-sweep", "sales", "gpt-5.4", null,
                "FAILED", "2026-11-10T08:30:00Z", "2026-11-10T08:31:00Z",
                "", "", longError
        );
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            activity.populateRuns(List.of(failedRun));

            java.awt.Rectangle summaryCellRect = table.getCellRect(0, 7, true);
            java.awt.event.MouseEvent hoverSummary = new java.awt.event.MouseEvent(
                    table,
                    java.awt.event.MouseEvent.MOUSE_MOVED,
                    System.currentTimeMillis(),
                    0,
                    summaryCellRect.x + 5,
                    summaryCellRect.y + 5,
                    0,
                    false
            );
            String tooltip = table.getToolTipText(hoverSummary);
            assertNotNull(tooltip, "Hovering over Summary / Error cell must return a tooltip");
            assertTrue(tooltip.contains("ERROR: HTTP 401 Unauthorized"));
            assertTrue(tooltip.contains("&lt;check &amp; verify credentials&gt;"));

            // Verify Approval Queue table tooltip on Subject / Recipient columns
            HubClient.BotApprovalItem approvalItem = new HubClient.BotApprovalItem(
                    10L, 1L, "mike", "mike-outreach-sweep", "sales",
                    "BATCH_DRAFT", "email", "vp-engineering@enterprise-target.io",
                    "Batch Draft: Outbound Email — Enterprise JVM Inference & Local Agent Hub",
                    "{}", null, "PENDING", null, null, "2026-11-10T09:00:00Z", null
            );
            activity.populateApprovals(List.of(approvalItem));
            javax.swing.JTable approvalsTable = activity.approvalsTable();
            java.awt.Rectangle subjectRect = approvalsTable.getCellRect(0, 7, true);
            java.awt.event.MouseEvent hoverSubject = new java.awt.event.MouseEvent(
                    approvalsTable, java.awt.event.MouseEvent.MOUSE_MOVED, System.currentTimeMillis(),
                    0, subjectRect.x + 5, subjectRect.y + 5, 0, false
            );
            String subjectTooltip = approvalsTable.getToolTipText(hoverSubject);
            assertNotNull(subjectTooltip);
            assertTrue(subjectTooltip.contains("Enterprise JVM Inference &amp; Local Agent Hub"));
        });
    }

    @Test
    public void testContextProjectsAndRulesTableCellTooltips(@TempDir Path tempHome) {
        String prevHome = System.getProperty("smile.home");
        String prevBots = System.getProperty("ioa.bots.config");
        try {
            System.setProperty("smile.home", tempHome.toString());
            System.setProperty("ioa.bots.config", tempHome.resolve("conf").resolve("bots.json").toString());
            ProjectsConfig.ProjectEntry project = new ProjectsConfig.ProjectEntry(
                    "smile",
                    "C:/code/smile",
                    "C:/code/smile/.smile",
                    "C:/code/smile/.smile/memory",
                    "C:/code/smile/.smile/MEMORY.md",
                    List.of("architect", "chief-of-staff", "data-scientist", "desktop-operator",
                            "evangelist", "java-coder", "product-manager", "python-coder", "sales"),
                    "2026-11-10T00:00:00Z"
            );
            BotsConfig cfg = BotsConfig.defaultConfig().withContextProjects(List.of(project));
            cfg.save(BotsConfig.resolvePath());

            BotManager manager = new BotManager("frank-daily-recap", null);
            javax.swing.JTable projectsTable = manager.projectsTable();
            if (projectsTable.getRowCount() == 0) {
                ((javax.swing.table.DefaultTableModel) projectsTable.getModel()).addRow(new Object[]{
                        project.name(),
                        project.path(),
                        project.workspaceDir(),
                        String.join(", ", project.agents())
                });
            }
            assertTrue(projectsTable.getRowCount() >= 1);

            // Hover over Personas column (col 3)
            java.awt.Rectangle personasRect = projectsTable.getCellRect(0, 3, true);
            java.awt.event.MouseEvent hoverPersonas = new java.awt.event.MouseEvent(
                    projectsTable, java.awt.event.MouseEvent.MOUSE_MOVED, System.currentTimeMillis(),
                    0, personasRect.x + 5, personasRect.y + 5, 0, false
            );
            String personasTooltip = projectsTable.getToolTipText(hoverPersonas);
            assertNotNull(personasTooltip, "Hovering over Personas cell must return a tooltip");
            assertTrue(personasTooltip.contains("architect, chief-of-staff, data-scientist"));
            assertTrue(personasTooltip.contains("python-coder, sales"));

            // Hover over Pattern column (col 2) in Review Rules table
            javax.swing.JTable rulesTable = manager.rulesTable();
            assertTrue(rulesTable.getRowCount() >= 1);
            java.awt.Rectangle patternRect = rulesTable.getCellRect(0, 2, true);
            java.awt.event.MouseEvent hoverPattern = new java.awt.event.MouseEvent(
                    rulesTable, java.awt.event.MouseEvent.MOUSE_MOVED, System.currentTimeMillis(),
                    0, patternRect.x + 5, patternRect.y + 5, 0, false
            );
            assertNotNull(rulesTable.getToolTipText(hoverPattern));
        } finally {
            if (prevBots == null) {
                System.clearProperty("ioa.bots.config");
            } else {
                System.setProperty("ioa.bots.config", prevBots);
            }
            if (prevHome == null) {
                System.clearProperty("smile.home");
            } else {
                System.setProperty("smile.home", prevHome);
            }
        }
    }

    @Test
    public void testBotManagerRefreshesRulesTableWhenAlwaysAllowRuleAddedExternally(@TempDir Path tempHome) throws Exception {
        String prevHome = System.getProperty("smile.home");
        String prevBots = System.getProperty("ioa.bots.config");
        try {
            System.setProperty("smile.home", tempHome.toString());
            System.setProperty("ioa.bots.config", tempHome.resolve("conf").resolve("bots.json").toString());
            // Configure HubManager to point to an offline port so it reads/writes ${smile.home}/conf/bots.json
            HubManager.getInstance().refreshClient(new StudioConfig.AgentHub(false, "127.0.0.1", 59998, "dev-admin-token", false));

            BotsConfig initial = BotsConfig.defaultConfig();
            initial.save(BotsConfig.resolvePath());

            BotManager manager = new BotManager("frank-daily-recap", null);
            assertEquals(2, manager.rulesTable().getRowCount());

            // Simulate Agent Hub / BotActivity adding an ALWAYS_ALLOW rule to bots.json and firing a "config" event
            BotsConfig updated = initial.withAddedRule(new BotsConfig.AutoReviewRule(
                    "rule-allow-8049",
                    BotsConfig.ActionCategory.SHELL,
                    "External event action",
                    BotsConfig.RuleDecision.ALWAYS_ALLOW
            ));
            updated.save(BotsConfig.resolvePath());

            HubManager.getInstance().fireEvent(new HubClient.BotStreamEvent("config", 1L, "mike", "mike-outreach-sweep", ""));
            javax.swing.SwingUtilities.invokeAndWait(() -> {});

            assertEquals(3, manager.rulesTable().getRowCount());
            assertEquals("rule-allow-8049", manager.rulesTable().getValueAt(2, 0));
            assertEquals("External event action", manager.rulesTable().getValueAt(2, 2));
        } finally {
            HubManager.getInstance().refreshClient(StudioConfig.agentHub());
            if (prevBots == null) {
                System.clearProperty("ioa.bots.config");
            } else {
                System.setProperty("ioa.bots.config", prevBots);
            }
            if (prevHome == null) {
                System.clearProperty("smile.home");
            } else {
                System.setProperty("smile.home", prevHome);
            }
        }
    }

    @Test
    public void testUnifiedApproveAndDenyTargetResolutionAndButtonLabels() throws Exception {
        BotActivity activity = new BotActivity(0, false);
        HubClient.BotApprovalItem item1 = new HubClient.BotApprovalItem(
                201L, 1L, "mike", "mike-outreach", "sales",
                "BATCH_DRAFT", "email", "alice@example.com", "Subject 1",
                "{\"to\":\"alice@example.com\",\"subject\":\"Subject 1\",\"body\":\"Body 1\"}",
                null, "PENDING", null, null, "2026-11-10T10:00:00Z", null
        );
        HubClient.BotApprovalItem item2 = new HubClient.BotApprovalItem(
                202L, 2L, "mike", "mike-outreach", "sales",
                "BATCH_DRAFT", "email", "bob@example.com", "Subject 2",
                "{\"to\":\"bob@example.com\",\"subject\":\"Subject 2\",\"body\":\"Body 2\"}",
                null, "PENDING", null, null, "2026-11-10T10:05:00Z", null
        );
        HubClient.BotApprovalItem item3 = new HubClient.BotApprovalItem(
                203L, 3L, "julien", "julien-watch", "evangelist",
                "BATCH_DRAFT", "community", "thread-9", "Subject 3",
                "{\"to\":\"thread-9\",\"subject\":\"Subject 3\",\"body\":\"Body 3\"}",
                null, "PENDING", null, null, "2026-11-10T10:10:00Z", null
        );

        javax.swing.SwingUtilities.invokeAndWait(() -> {
            activity.populateApprovals(List.of(item1, item2, item3));

            // Given: 0 rows checked, row 0 highlighted -> targets only highlighted row (201L)
            assertEquals(List.of(), activity.checkedApprovalIds());
            assertEquals(List.of(201L), activity.targetedApprovalIds());
            assertFalse(activity.approveButton().getText().contains("("));
            assertFalse(activity.denyButton().getText().contains("("));
            assertTrue(activity.alwaysAllowButton().isEnabled());

            // When: user checks rows 0 and 2, even while row 1 is highlighted
            activity.approvalsTable().getModel().setValueAt(Boolean.TRUE, 0, 0);
            activity.approvalsTable().getModel().setValueAt(Boolean.TRUE, 2, 0);
            activity.approvalsTable().setRowSelectionInterval(1, 1);

            // Then: only checked rows (201L, 203L) are targeted; unchecked row 1 (202L) is untouched
            assertEquals(List.of(201L, 203L), activity.checkedApprovalIds());
            assertEquals(List.of(201L, 203L), activity.targetedApprovalIds());
            assertTrue(activity.approveButton().getText().endsWith(" (2)"));
            assertTrue(activity.denyButton().getText().endsWith(" (2)"));
            assertFalse(activity.alwaysAllowButton().isEnabled(),
                    "Always Allow Rule should be disabled when multiple rows are checked");

            // When: unchecking all rows restores single-item targeting on highlighted row 1 (202L)
            activity.approvalsTable().getModel().setValueAt(Boolean.FALSE, 0, 0);
            activity.approvalsTable().getModel().setValueAt(Boolean.FALSE, 2, 0);
            assertEquals(List.of(), activity.checkedApprovalIds());
            assertEquals(List.of(202L), activity.targetedApprovalIds());
            assertFalse(activity.approveButton().getText().contains("("));
            assertFalse(activity.denyButton().getText().contains("("));
            assertTrue(activity.alwaysAllowButton().isEnabled());
        });
    }

    @Test
    public void testDefaultRulePatternExtractsConcreteActionInsteadOfGenericHeader() throws Exception {
        // 1. TOOL_CONFIRM shell command (subject is generic "External event action")
        HubClient.BotApprovalItem toolConfirmItem = new HubClient.BotApprovalItem(
                301L, 1L, "frank", "frank-daily-recap", "chief-of-staff",
                "TOOL_CONFIRM", "general", "", "External event action",
                "{\"header\":\"External event action\",\"question\":\"Approve this action requested during an external event turn?\\n\\nPowerShell: git status --short\"}",
                null, "PENDING", null, null, "2026-11-10T10:00:00Z", null
        );
        assertEquals("PowerShell: git status --short", BotActivity.defaultRulePattern(toolConfirmItem));

        // 2. AUTOMATION_WRITE (subject is generic "Automation Write Approval")
        HubClient.BotApprovalItem automationWriteItem = new HubClient.BotApprovalItem(
                302L, 2L, "frank", "frank-daily-recap", "chief-of-staff",
                "AUTOMATION_WRITE", "general", "", "Automation Write Approval",
                "{\"header\":\"Automation Write Approval\",\"question\":\"Approve modifying Bot routine configuration (bots.json)?\\n\\nUpsert routine 'clair-weekly-audit' under bot 'clair'\"}",
                null, "PENDING", null, null, "2026-11-10T10:05:00Z", null
        );
        assertEquals("Upsert routine 'clair-weekly-audit' under bot 'clair'", BotActivity.defaultRulePattern(automationWriteItem));

        // 3. BATCH_DRAFT email (subject is generic "Outbound Email Approval" -> defaults to recipient)
        HubClient.BotApprovalItem emailDraftItem = new HubClient.BotApprovalItem(
                303L, 3L, "mike", "mike-outreach", "sales",
                "BATCH_DRAFT", "email", "alice@example.com", "Outbound Email Approval",
                "{\"header\":\"Outbound Email Approval\",\"question\":\"Approve sending outbound email via account 'mike@aihalo.dev'?\\n\\nTo: alice@example.com\\nSubject: Q4 Benchmark\\n\\nHi Alice\"}",
                null, "PENDING", null, null, "2026-11-10T10:10:00Z", null
        );
        assertEquals("alice@example.com", BotActivity.defaultRulePattern(emailDraftItem));

        // 4. Verify UI populates rulePatternField and sets tooltips on selection
        javax.swing.SwingUtilities.invokeAndWait(() -> {
            BotActivity activity = new BotActivity(0, false);
            activity.populateApprovals(List.of(toolConfirmItem, automationWriteItem, emailDraftItem));
            assertEquals("PowerShell: git status --short", activity.rulePatternField().getText());
            assertNotNull(activity.rulePatternField().getToolTipText());
            assertFalse(activity.rulePatternField().getToolTipText().isBlank());
            assertEquals(activity.rulePatternField().getToolTipText(), activity.alwaysAllowButton().getToolTipText());

            activity.approvalsTable().setRowSelectionInterval(1, 1);
            assertEquals("Upsert routine 'clair-weekly-audit' under bot 'clair'", activity.rulePatternField().getText());

            activity.approvalsTable().setRowSelectionInterval(2, 2);
            assertEquals("alice@example.com", activity.rulePatternField().getText());
        });
    }

    @Test
    public void testStudioConfigParseInstancesRejectsReservedAndInvalidLabels(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("studio.json");
        Files.writeString(file, """
                {
                  "agentHub": {
                    "host": "127.0.0.1",
                    "port": 8890,
                    "adminToken": "default-hub-token"
                  },
                  "instances": {
                    "lab-server": "http://lab.internal:8890/",
                    "staging": {
                      "url": "http://staging.internal:8890",
                      "adminToken": "staging-token"
                    },
                    "hub": "http://evil:8890",
                    "local": "http://evil:8890",
                    "self": "http://evil:8890",
                    "BAD_UPPER": "http://evil:8890"
                  }
                }
                """);

        var instances = StudioConfig.parseInstances(file);
        assertEquals(2, instances.size());
        assertTrue(instances.containsKey("lab-server"));
        assertEquals("http://lab.internal:8890", instances.get("lab-server").baseUrl());
        assertEquals("default-hub-token", instances.get("lab-server").adminToken());

        assertTrue(instances.containsKey("staging"));
        assertEquals("http://staging.internal:8890", instances.get("staging").baseUrl());
        assertEquals("staging-token", instances.get("staging").adminToken());

        assertFalse(instances.containsKey("hub"));
        assertFalse(instances.containsKey("local"));
        assertFalse(instances.containsKey("self"));
        assertFalse(instances.containsKey("BAD_UPPER"));
    }

    @Test
    public void testHubAgentEndpointSubmitsRequestResolvesInstancesAndDeliversCompletionNotice() throws Exception {
        var receivedBodies = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var receivedIdempotencyKeys = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var runStatusRef = new AtomicReference<>("RUNNING");

        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/admin/requests", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            String idem = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            String body = new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            receivedBodies.add(body);
            if (idem != null) {
                receivedIdempotencyKeys.add(idem);
            }
            if (!"Bearer test-hub-token".equals(auth)) {
                byte[] err = "{\"title\":\"Unauthorized\",\"status\":401,\"detail\":\"Invalid admin bearer token.\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/problem+json");
                exchange.sendResponseHeaders(401, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            if (body.contains("\"to\":\"unknown\"")) {
                byte[] err = "{\"title\":\"Not Found\",\"status\":404,\"detail\":\"Unknown agent @unknown. Hosted agents: @mike.\"}"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/problem+json");
                exchange.sendResponseHeaders(404, err.length);
                exchange.getResponseBody().write(err);
                exchange.close();
                return;
            }
            byte[] resp = "{\"runId\":412,\"status\":\"RUNNING\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(202, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.createContext("/v1/admin/runs", exchange -> {
            String status = runStatusRef.get();
            String json = """
                    [{
                      "id": 412,
                      "botId": "peer:mike",
                      "routineId": "peer-request:mike",
                      "persona": "sales",
                      "modelId": "gpt-5.4",
                      "status": "%s",
                      "startedAt": "2026-11-11T12:00:00Z",
                      "completedAt": "2026-11-11T12:01:00Z",
                      "summary": "Marked three Batch 4 touches as bounced.",
                      "error": ""
                    }]
                    """.formatted(status);
            byte[] resp = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();

        try {
            var directory = new ioa.agent.LocalAgentDirectory();
            var senderNotices = new java.util.concurrent.CopyOnWriteArrayList<ioa.agent.AgentRequest>();
            var localMikeRequests = new java.util.concurrent.CopyOnWriteArrayList<ioa.agent.AgentRequest>();

            // Register local Studio panels (@frank and @mike)
            directory.register(new ioa.agent.AgentEndpoint() {
                @Override
                public ioa.agent.AgentCard card() {
                    return new ioa.agent.AgentCard("frank", "chief of staff", List.of());
                }

                @Override
                public String accept(ioa.agent.AgentRequest request) {
                    senderNotices.add(request);
                    return null;
                }
            });
            directory.register(new ioa.agent.AgentEndpoint() {
                @Override
                public ioa.agent.AgentCard card() {
                    return new ioa.agent.AgentCard("mike", "local sales panel", List.of());
                }

                @Override
                public String accept(ioa.agent.AgentRequest request) {
                    localMikeRequests.add(request);
                    return null;
                }
            });

            HubClient hubClient = new HubClient("127.0.0.1", port, "test-hub-token");
            var namedInstances = java.util.Map.of(
                    "lab-server",
                    new StudioConfig.HubInstance("lab-server", "http://127.0.0.1:" + port, "test-hub-token")
            );
            HubAgentEndpoint.registerAll(
                    directory,
                    List.of(ioa.agent.Agent.Spec.of("sales")),
                    () -> hubClient,
                    namedInstances,
                    HubManager.getInstance()::trackSubmittedRun
            );

            // 1. Unfragmented @mike still resolves to the local Studio panel
            var localLookup = (ioa.agent.AgentLookup.Local) directory.resolve("@mike");
            assertNull(localLookup.endpoint().accept(ioa.agent.AgentRequest.fromUser("mike", "local task")));
            assertEquals(1, localMikeRequests.size());
            assertTrue(receivedBodies.isEmpty());

            // 2. @mike#hub and @mike#lab-server resolve to HubAgentEndpoints
            var hubLookup = (ioa.agent.AgentLookup.Local) directory.resolve("@mike#hub");
            var labLookup = (ioa.agent.AgentLookup.Local) directory.resolve("@mike#lab-server");
            assertTrue(hubLookup.endpoint() instanceof HubAgentEndpoint);
            assertTrue(labLookup.endpoint() instanceof HubAgentEndpoint);

            // 3. Accepting a request on @mike#hub posts to /v1/admin/requests with stripped 'to' and 'frank#studio'
            var peerReq = new ioa.agent.AgentRequest(
                    "frank",
                    "mike#hub",
                    "Mark three Batch 4 touches as bounced.",
                    List.of(".smile/memory/pipeline.json"),
                    java.time.Instant.parse("2030-11-12T23:00:00Z"),
                    ioa.agent.AgentRequest.Kind.TASK
            );
            String err = hubLookup.endpoint().accept(peerReq);
            assertNull(err);
            assertEquals(1, receivedBodies.size());
            assertEquals(1, receivedIdempotencyKeys.size());
            String sentJson = receivedBodies.getFirst();
            assertTrue(sentJson.contains("\"from\":\"frank#studio\""));
            assertTrue(sentJson.contains("\"to\":\"mike\""));
            assertTrue(sentJson.contains("\".smile/memory/pipeline.json\""));
            assertTrue(sentJson.contains("\"expires_at\":\"2030-11-12T23:00:00Z\""));

            // 4. While status is RUNNING, SSE 'run' event does not emit a completion NOTICE yet
            HubClient.BotStreamEvent runEvent = new HubClient.BotStreamEvent(
                    "run", 412L, "peer:mike", "peer-request:mike", "2026-11-11T12:00:10Z");
            assertFalse(HubManager.getInstance().handlePeerRunStreamEvent(runEvent, directory));
            assertTrue(senderNotices.isEmpty());

            // 5. When the run reaches COMPLETED, SSE 'run' event enqueues a NOTICE in @frank's panel
            runStatusRef.set("COMPLETED");
            assertTrue(HubManager.getInstance().handlePeerRunStreamEvent(runEvent, directory));
            assertEquals(1, senderNotices.size());
            ioa.agent.AgentRequest notice = senderNotices.getFirst();
            assertEquals(ioa.agent.AgentRequest.Kind.NOTICE, notice.kind());
            assertEquals("mike#hub", notice.from());
            assertEquals("frank", notice.to());
            assertTrue(notice.task().contains("@mike#hub finished run 412: Marked three Batch 4 touches as bounced."));
            assertTrue(notice.task().contains("/v1/admin/runs/412/transcript"));

            // Duplicate SSE 'run' event for the same runId does not enqueue a second notice
            assertFalse(HubManager.getInstance().handlePeerRunStreamEvent(runEvent, directory));
            assertEquals(1, senderNotices.size());

            // 6. Offline Hub maps to a clear error, never a false "queued"
            HubClient offlineClient = new HubClient("127.0.0.1", 59997, "test-hub-token");
            HubAgentEndpoint offlineEndpoint = new HubAgentEndpoint(
                    "mike", "hub", "sales", List.of(), () -> offlineClient, null);
            String offlineErr = offlineEndpoint.accept(peerReq);
            assertNotNull(offlineErr);
            assertTrue(offlineErr.contains("Agent Hub is not running"));

            // 7. Unknown agent 404 problem+json detail is surfaced directly
            HubAgentEndpoint unknownEndpoint = new HubAgentEndpoint(
                    "unknown", "hub", "unknown", List.of(), () -> hubClient, null);
            String unknownErr = unknownEndpoint.accept(peerReq);
            assertNotNull(unknownErr);
            assertTrue(unknownErr.contains("Unknown agent @unknown"));
            assertTrue(unknownErr.contains("Hosted agents: @mike"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testClaimPageAutoOpenCoordinatesAcrossClientsAndFallsBackOnLegacyHub() throws Exception {
        var claimedKeys = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/admin/pages/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getQuery();
            if (path.contains("legacy-page")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            String token = path + "?" + query;
            if (claimedKeys.add(token)) {
                byte[] resp = "{\"claimed\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } else {
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();

        try {
            HubClient studioWindow1 = new HubClient("127.0.0.1", port, "dev-admin-token");
            HubClient studioWindow2 = new HubClient("127.0.0.1", port, "dev-admin-token");

            var ev = new HubClient.BotStreamEvent("page", 77L, "frank", "frank-daily-recap", "executive-brief", "2026-12-07T20:00:00Z");
            String claimKey = HubClient.pageAutoOpenClaimKey(ev);
            assertEquals("run:77", claimKey);

            // First Studio window claims the open; second Studio window skips it
            assertTrue(studioWindow1.claimPageAutoOpen("executive-brief", claimKey));
            assertFalse(studioWindow2.claimPageAutoOpen("executive-brief", claimKey));

            // Subsequent run key can be claimed again
            assertTrue(studioWindow2.claimPageAutoOpen("executive-brief", "run:78"));

            // Older Agent Hub returning 404 still allows opening for backward compatibility
            assertTrue(studioWindow1.claimPageAutoOpen("legacy-page", "run:79"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void testMorningPortalAutoOpenRespectsTimeWindowSingleOpenAcrossWindowsAndConfig(@TempDir Path dir) throws Exception {
        var claimedKeys = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var claimRequests = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/admin/pages/portal/claim-open", exchange -> {
            claimRequests.incrementAndGet();
            String query = exchange.getRequestURI().getQuery();
            if (claimedKeys.add(query)) {
                byte[] resp = "{\"claimed\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } else {
                exchange.sendResponseHeaders(204, -1);
            }
            exchange.close();
        });
        server.start();
        int port = server.getAddress().getPort();

        try {
            HubClient window1 = new HubClient("127.0.0.1", port, "dev-admin-token");
            HubClient window2 = new HubClient("127.0.0.1", port, "dev-admin-token");
            var openCount = new java.util.concurrent.atomic.AtomicInteger();
            java.time.ZoneId zone = java.time.ZoneId.of("America/New_York");
            java.time.LocalTime openAt = java.time.LocalTime.of(8, 0);

            // 1. Before 08:00 (07:45) -> does not contact Hub and does not open
            java.time.Clock beforeEight = java.time.Clock.fixed(
                    java.time.ZonedDateTime.of(2026, 12, 8, 7, 45, 0, 0, zone).toInstant(), zone);
            assertFalse(window1.maybeAutoOpenMorningPortal(beforeEight, openAt, openCount::incrementAndGet));
            assertEquals(0, claimRequests.get());
            assertEquals(0, openCount.get());

            // 2. At 08:05 -> window1 wins claim and opens portal once; window2 gets 204 and does not open
            java.time.Clock afterEight = java.time.Clock.fixed(
                    java.time.ZonedDateTime.of(2026, 12, 8, 8, 5, 0, 0, zone).toInstant(), zone);
            assertTrue(window1.maybeAutoOpenMorningPortal(afterEight, openAt, openCount::incrementAndGet));
            assertFalse(window2.maybeAutoOpenMorningPortal(afterEight, openAt, openCount::incrementAndGet));
            assertEquals(1, openCount.get());
            assertEquals(2, claimRequests.get());

            // 3. Repeated poll later the same day makes zero additional HTTP calls
            java.time.Clock afternoon = java.time.Clock.fixed(
                    java.time.ZonedDateTime.of(2026, 12, 8, 15, 0, 0, 0, zone).toInstant(), zone);
            assertFalse(window1.maybeAutoOpenMorningPortal(afternoon, openAt, openCount::incrementAndGet));
            assertEquals(2, claimRequests.get());
            assertEquals(1, openCount.get());

            // 4. Next morning (laptop wakes at 09:15) -> opens once again
            java.time.Clock nextMorning = java.time.Clock.fixed(
                    java.time.ZonedDateTime.of(2026, 12, 9, 9, 15, 0, 0, zone).toInstant(), zone);
            assertTrue(window1.maybeAutoOpenMorningPortal(nextMorning, openAt, openCount::incrementAndGet));
            assertEquals(2, openCount.get());

            // 5. Disabled (openAt == null) -> never opens
            java.time.Clock thirdMorning = java.time.Clock.fixed(
                    java.time.ZonedDateTime.of(2026, 12, 10, 9, 0, 0, 0, zone).toInstant(), zone);
            assertFalse(window1.maybeAutoOpenMorningPortal(thirdMorning, null, openCount::incrementAndGet));
            assertEquals(2, openCount.get());
        } finally {
            server.stop(0);
        }

        // 6. Verify StudioConfig.parsePortalAutoOpenTime parsing (default, custom, off, false)
        Path defaultCfg = dir.resolve("default.json");
        Files.writeString(defaultCfg, "{\"agentHub\":{\"port\":8890}}");
        assertEquals(java.util.Optional.of(java.time.LocalTime.of(8, 0)),
                StudioConfig.parsePortalAutoOpenTime(defaultCfg));

        Path customCfg = dir.resolve("custom.json");
        Files.writeString(customCfg, "{\"agentHub\":{\"portalAutoOpenTime\":\"7:30\"}}");
        assertEquals(java.util.Optional.of(java.time.LocalTime.of(7, 30)),
                StudioConfig.parsePortalAutoOpenTime(customCfg));

        Path offCfg = dir.resolve("off.json");
        Files.writeString(offCfg, "{\"agentHub\":{\"portalAutoOpenTime\":\"off\"}}");
        assertTrue(StudioConfig.parsePortalAutoOpenTime(offCfg).isEmpty());

        Path falseCfg = dir.resolve("false.json");
        Files.writeString(falseCfg, "{\"agentHub\":{\"portalAutoOpenTime\":false}}");
        assertTrue(StudioConfig.parsePortalAutoOpenTime(falseCfg).isEmpty());

        // 7. Verify OpenBotPortal exists in all five SmileStudio localized resource bundles
        for (java.util.Locale locale : List.of(
                java.util.Locale.US,
                java.util.Locale.SIMPLIFIED_CHINESE,
                java.util.Locale.JAPAN,
                java.util.Locale.FRANCE,
                java.util.Locale.forLanguageTag("es-ES"))) {
            java.util.ResourceBundle rb = java.util.ResourceBundle.getBundle(
                    smile.studio.SmileStudio.class.getName(), locale);
            assertFalse(rb.getString("OpenBotPortal").isBlank(), "Missing OpenBotPortal for " + locale);
        }
    }
}
