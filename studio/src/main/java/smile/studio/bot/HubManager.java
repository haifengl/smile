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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;
import ioa.agent.AgentDirectory;
import ioa.agent.AgentLookup;
import ioa.agent.AgentRequest;
import ioa.agent.LocalAgentDirectory;
import ioa.agent.bot.ProjectsConfig;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.RequestCredentialProvider;
import ioa.agent.identity.oidc.OidcTokenManager;
import smile.shell.Hub;
import smile.shell.Serve;
import smile.studio.ProcessPanel;
import smile.studio.ServeManager;
import smile.studio.StudioConfig;

/**
 * Manages the Agent Hub &amp; Bot runtime service for a SMILE Studio session.
 *
 * <p>Mirrors {@link ServeManager}: if an Agent Hub is already running at the
 * configured {@code host:port} (either launched via {@code smile hub} in a terminal
 * or running remotely), {@link #start(String, int, String)} attaches to it without
 * spawning a second JVM. Otherwise, it launches {@code $SMILE_HOME/hub/quarkus-run.jar}
 * in a {@link ProcessPanel}, syncs tracked
 * Studio projects from {@code ${smile.home}/conf/projects.json}, and stops the child
 * process on Studio exit unless {@code keepAliveOnExit} is enabled in {@code studio.json}.
 *
 * @author Haifeng Li
 */
public final class HubManager {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(HubManager.class);
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(90);
    private static final long READY_POLL_MS = 400L;

    private static final HubManager INSTANCE = new HubManager();

    private final ProcessPanel panel = new ProcessPanel(1000);
    private final List<Consumer<ProcessPanel>> startListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<ProcessPanel>> stopListeners = new CopyOnWriteArrayList<>();
    private final List<Consumer<HubClient.BotStreamEvent>> eventListeners = new CopyOnWriteArrayList<>();
    private final Map<Long, HubAgentEndpoint.SubmittedRun> pendingPeerRuns = new ConcurrentHashMap<>();
    private final AtomicReference<Thread> sseThread = new AtomicReference<>();

    // ---- State guarded by `this`. Never perform network or blocking I/O while holding it. ----
    private Process process;
    private String host;
    private int port;
    private String adminToken;
    private String baseUrl;
    private String ssoProfile;
    private String oidcResource;
    private boolean remoteOrHttps;
    private HubClient client;
    private volatile boolean attached;
    private volatile boolean stoppedByUser;
    /** Incremented by start() and stop() to invalidate in-flight starts and probes. */
    private long generation;

    private HubManager() {
    }

    /** Returns the singleton manager. */
    public static HubManager getInstance() {
        return INSTANCE;
    }

    /**
     * Returns {@code true} when either the managed child process is alive or
     * a remote/attached Agent Hub responds ready at {@link #baseUrl()}.
     */
    public boolean isRunning() {
        HubClient c;
        synchronized (this) {
            if (process != null && process.isAlive()) {
                return true;
            }
            c = client;
        }
        return c != null && c.isReady();
    }

    /** Returns the base URL of the connected Agent Hub, or {@code null} when not connected. */
    public synchronized String baseUrl() {
        return client == null ? null : client.baseUrl();
    }

    /**
     * Returns the {@link HubClient} (creating one with default {@link StudioConfig#agentHub()}
     * settings if none has been initialized yet, so offline config operations always work).
     */
    public synchronized HubClient client() {
        if (client == null) {
            applyConfigLocked(StudioConfig.agentHub());
        }
        return client;
    }

    /**
     * Refreshes the {@link HubClient} target host, port, admin token, and optional
     * HTTPS/OIDC settings from the given {@link StudioConfig.AgentHub} configuration.
     *
     * @param cfg the updated Agent Hub settings.
     */
    public synchronized void refreshClient(StudioConfig.AgentHub cfg) {
        if (cfg == null) {
            return;
        }
        applyConfigLocked(cfg);
    }

    private void applyConfigLocked(StudioConfig.AgentHub cfg) {
        StudioConfig.AgentHub effective = cfg == null ? StudioConfig.DEFAULT_AGENT_HUB : cfg;
        this.host = (effective.host() == null || effective.host().isBlank())
                ? StudioConfig.DEFAULT_HOST
                : effective.host().trim();
        this.port = effective.port() > 0 ? effective.port() : StudioConfig.DEFAULT_HUB_PORT;
        this.adminToken = (effective.adminToken() == null || effective.adminToken().isBlank())
                ? StudioConfig.DEFAULT_HUB_ADMIN_TOKEN
                : effective.adminToken().trim();
        this.baseUrl = effective.effectiveBaseUrl();
        this.ssoProfile = effective.ssoProfile();
        this.oidcResource = effective.oidcResource();
        this.remoteOrHttps = !isLocalHost(effective.effectiveHost()) || effective.usesHttps();
        this.client = createClient(effective);
    }

    static HubClient createClient(StudioConfig.AgentHub cfg) {
        StudioConfig.AgentHub effective = cfg == null ? StudioConfig.DEFAULT_AGENT_HUB : cfg;
        String targetBaseUrl = effective.effectiveBaseUrl();
        if (effective.usesOidc()) {
            EnterpriseEntitlement.requireCommercial("Enterprise OIDC SSO for Agent Hub");
            RequestCredentialProvider provider = OidcTokenManager.getInstance()
                    .credentialProvider(effective.ssoProfile(), effective.oidcResource(), null);
            return new HubClient(targetBaseUrl, provider);
        }
        String token = (effective.adminToken() == null || effective.adminToken().isBlank())
                ? StudioConfig.DEFAULT_HUB_ADMIN_TOKEN
                : effective.adminToken().trim();
        return new HubClient(targetBaseUrl, token);
    }

    /**
     * Returns the console output panel for the local Agent Hub process.
     *
     * @return the process panel.
     */
    public ProcessPanel panel() {
        return panel;
    }

    /**
     * Registers a listener invoked on the Swing EDT when the local Agent Hub process starts.
     *
     * @param listener callback receiving the {@link ProcessPanel}.
     */
    public void addStartListener(Consumer<ProcessPanel> listener) {
        if (listener != null) {
            startListeners.add(listener);
        }
    }

    /**
     * Removes a previously registered start listener.
     *
     * @param listener the listener to remove.
     */
    public void removeStartListener(Consumer<ProcessPanel> listener) {
        startListeners.remove(listener);
    }

    /**
     * Registers a listener invoked on the Swing EDT when the local Agent Hub process stops.
     *
     * @param listener callback receiving the {@link ProcessPanel}.
     */
    public void addStopListener(Consumer<ProcessPanel> listener) {
        if (listener != null) {
            stopListeners.add(listener);
        }
    }

    /**
     * Removes a previously registered stop listener.
     *
     * @param listener the listener to remove.
     */
    public void removeStopListener(Consumer<ProcessPanel> listener) {
        stopListeners.remove(listener);
    }

    /**
     * Registers a listener invoked on the Swing EDT whenever a Server-Sent Event
     * arrives from the Agent Hub ({@code GET /v1/admin/events/stream}), and starts
     * the background SSE subscriber loop if not already active.
     *
     * @param listener callback receiving each {@link HubClient.BotStreamEvent}.
     */
    public void addEventListener(Consumer<HubClient.BotStreamEvent> listener) {
        if (listener != null) {
            eventListeners.add(listener);
            ensureEventStreamRunning();
        }
    }

    /**
     * Removes a previously registered SSE listener.
     *
     * @param listener the listener to remove.
     */
    public void removeEventListener(Consumer<HubClient.BotStreamEvent> listener) {
        eventListeners.remove(listener);
    }

    /**
     * Broadcasts a local or remote {@link HubClient.BotStreamEvent} to all registered
     * UI listeners on the Swing EDT.
     *
     * @param event the event to dispatch.
     */
    public void fireEvent(HubClient.BotStreamEvent event) {
        if (event == null) {
            return;
        }
        if (attached && (process == null || !process.isAlive())
                && event.type() != null && !"disconnected".equals(event.type())) {
            panel.appendLine(formatStreamEventLine(event));
        }
        if ("run".equals(event.type()) && event.runId() != null && pendingPeerRuns.containsKey(event.runId())) {
            Thread.ofVirtual().name("hub-peer-run-notice").start(
                    () -> handlePeerRunStreamEvent(event, LocalAgentDirectory.shared()));
        }
        if (eventListeners.isEmpty()) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            for (Consumer<HubClient.BotStreamEvent> l : eventListeners) {
                try {
                    l.accept(event);
                } catch (Exception ignored) {
                }
            }
        });
    }

    /**
     * Tracks a peer request run submitted from SMILE Studio to an Agent Hub so
     * that when the run reaches a terminal status on the SSE stream, a completion
     * {@link AgentRequest.Kind#NOTICE} is delivered to the sending panel.
     *
     * @param runId the Hub run ID.
     * @param run   the submitted run metadata.
     */
    public void trackSubmittedRun(Long runId, HubAgentEndpoint.SubmittedRun run) {
        if (runId == null || run == null) {
            return;
        }
        pendingPeerRuns.put(runId, run);
        if (attached || (process != null && process.isAlive())) {
            ensureEventStreamRunning();
        }
    }

    /**
     * Evaluates a {@code "run"} SSE event against tracked Studio peer requests and,
     * when the run has reached {@code COMPLETED}, {@code FAILED}, or {@code CANCELLED},
     * enqueues an {@link AgentRequest.Kind#NOTICE} in the sending panel's session.
     *
     * @param event     the received SSE stream event.
     * @param directory the directory used to resolve the sending Studio panel.
     * @return {@code true} when a completion notice was enqueued.
     */
    public boolean handlePeerRunStreamEvent(HubClient.BotStreamEvent event, AgentDirectory directory) {
        if (event == null || !"run".equals(event.type()) || event.runId() == null || directory == null) {
            return false;
        }
        HubAgentEndpoint.SubmittedRun tracked = pendingPeerRuns.get(event.runId());
        if (tracked == null || tracked.client() == null) {
            return false;
        }
        var summaryOpt = tracked.client().findRun(event.runId());
        if (summaryOpt.isEmpty()) {
            return false;
        }
        HubClient.BotRunSummary summary = summaryOpt.get();
        if (!HubAgentEndpoint.isTerminalRunStatus(summary.status())) {
            return false;
        }
        if (!pendingPeerRuns.remove(event.runId(), tracked)) {
            return false;
        }
        AgentLookup lookup = directory.resolve(tracked.senderCallName());
        if (lookup instanceof AgentLookup.Local local) {
            String noticeText = HubAgentEndpoint.formatCompletionNotice(
                    tracked.targetInstanceName(), summary, tracked.client());
            local.endpoint().accept(AgentRequest.notice(
                    tracked.targetInstanceName(),
                    tracked.senderCallName(),
                    noticeText
            ));
            return true;
        }
        return false;
    }

    private static String formatStreamEventLine(HubClient.BotStreamEvent event) {
        StringBuilder sb = new StringBuilder("[Agent Hub] event=").append(event.type());
        if (event.botId() != null && !event.botId().isBlank()) {
            sb.append(" bot=").append(event.botId());
        }
        if (event.routineId() != null && !event.routineId().isBlank()) {
            sb.append(" routine=").append(event.routineId());
        }
        if (event.runId() != null) {
            sb.append(" runId=").append(event.runId());
        }
        if (event.pageSlug() != null && !event.pageSlug().isBlank()) {
            sb.append(" page=").append(event.pageSlug());
        }
        if (event.timestamp() != null && !event.timestamp().isBlank()) {
            sb.append(" at ").append(event.timestamp());
        }
        return sb.toString();
    }

    /**
     * Attaches to an already-running Agent Hub (if not explicitly stopped by the user)
     * and notifies start listeners so the {@code Agent Hub} tab opens in the workspace.
     */
    public void attachIfRunning() {
        HubClient c;
        long ticket;
        synchronized (this) {
            if (stoppedByUser || attached || (process != null && process.isAlive())) {
                return;
            }
            c = client();
            ticket = generation;
        }
        if (c != null && c.isReady()) {
            synchronized (this) {
                if (ticket != generation || stoppedByUser || attached || (process != null && process.isAlive())) {
                    return;
                }
                attached = true;
            }
            logger.info("Attached to running Agent Hub at {}", c.baseUrl());
            populateAttachedPanel();
            notifyStarted();
            syncTrackedProjects();
            ensureEventStreamRunning();
        }
    }

    /**
     * Starts the background SSE subscription loop if it is not already running.
     */
    public void ensureEventStreamRunning() {
        Thread t = Thread.ofVirtual().name("hub-sse-listener").unstarted(this::runEventStreamLoop);
        if (sseThread.compareAndSet(null, t)) {
            t.start();
        }
    }

    /**
     * Stops the background SSE subscription loop without terminating the Agent Hub process.
     */
    public void stopEventStream() {
        Thread t = sseThread.getAndSet(null);
        if (t != null) {
            t.interrupt();
        }
    }

    private void runEventStreamLoop() {
        Thread self = Thread.currentThread();
        try {
            while (sseThread.get() == self && !self.isInterrupted()) {
                try {
                    HubClient c = client();
                    if (c != null && c.isReady()) {
                        c.streamEvents(this::fireEvent);
                        if (sseThread.get() == self) {
                            fireEvent(new HubClient.BotStreamEvent("disconnected", null, "", "", ""));
                        }
                    }
                } catch (InterruptedException ex) {
                    self.interrupt();
                    break;
                } catch (Exception ignored) {
                }
                if (sseThread.get() != self || self.isInterrupted()) {
                    break;
                }
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ex) {
                    self.interrupt();
                    break;
                }
            }
        } finally {
            sseThread.compareAndSet(self, null);
        }
    }

    /**
     * Starts or attaches to the Agent Hub using the settings in {@code studio.json}.
     */
    public boolean start() {
        return start(StudioConfig.agentHub());
    }

    /**
     * Starts the local Agent Hub (or attaches if one is already running on {@code host:port}).
     *
     * @param host       the bind or target host.
     * @param port       the HTTP port.
     * @param adminToken the admin bearer token.
     * @return {@code true} when the service is running and ready.
     */
    public boolean start(String host, int port, String adminToken) {
        return start(new StudioConfig.AgentHub(true, host, port, adminToken, false));
    }

    /**
     * Starts a local Agent Hub or attaches to an already-running local/remote Agent Hub
     * described by {@code cfg}.
     *
     * <p>Never spawns a local {@code quarkus-run.jar} child process when targeting a
     * non-loopback hostname or an HTTPS {@code baseUrl}, and never holds the manager
     * monitor across network probes or {@link #awaitReady} so concurrent {@link #stop()}
     * calls take effect immediately.
     *
     * @param cfg the Agent Hub configuration.
     * @return {@code true} when the service is running and ready.
     */
    public boolean start(StudioConfig.AgentHub cfg) {
        StudioConfig.AgentHub effective = cfg == null ? StudioConfig.DEFAULT_AGENT_HUB : cfg;
        String targetHost = effective.effectiveHost();
        int targetPort = effective.port() > 0 ? effective.port() : StudioConfig.DEFAULT_HUB_PORT;
        String targetToken = (effective.adminToken() == null || effective.adminToken().isBlank())
                ? StudioConfig.DEFAULT_HUB_ADMIN_TOKEN
                : effective.adminToken().trim();
        String targetBaseUrl = effective.effectiveBaseUrl();
        boolean canSpawnLocal = isLocalHost(targetHost) && !effective.usesHttps();
        HubClient probe = createClient(effective);

        boolean sameRunningChild;
        boolean mustStopExisting;
        long ticket;
        synchronized (this) {
            boolean childAlive = process != null && process.isAlive();
            sameRunningChild = childAlive
                    && targetBaseUrl.equals(this.baseUrl)
                    && Objects.equals(targetToken, this.adminToken)
                    && Objects.equals(effective.ssoProfile(), this.ssoProfile)
                    && Objects.equals(effective.oidcResource(), this.oidcResource);
            mustStopExisting = childAlive && !sameRunningChild;
            this.stoppedByUser = false;
            this.host = (effective.host() == null || effective.host().isBlank()) ? StudioConfig.DEFAULT_HOST : effective.host().trim();
            this.port = targetPort;
            this.adminToken = targetToken;
            this.baseUrl = targetBaseUrl;
            this.ssoProfile = effective.ssoProfile();
            this.oidcResource = effective.oidcResource();
            this.remoteOrHttps = !canSpawnLocal;
            this.client = probe;
            ticket = ++generation;
        }

        // If our own managed local child process is already running on a different
        // host/port/token, stop and restart it; otherwise, if an external Agent Hub
        // is already reachable (e.g., started via `smile hub` or running remotely),
        // attach to it directly.
        if (sameRunningChild && probe.isReady()) {
            notifyStarted();
            syncTrackedProjects();
            return true;
        }
        if (mustStopExisting) {
            stop();
            synchronized (this) {
                this.stoppedByUser = false;
                this.host = (effective.host() == null || effective.host().isBlank()) ? StudioConfig.DEFAULT_HOST : effective.host().trim();
                this.port = targetPort;
                this.adminToken = targetToken;
                this.baseUrl = targetBaseUrl;
                this.ssoProfile = effective.ssoProfile();
                this.oidcResource = effective.oidcResource();
                this.remoteOrHttps = !canSpawnLocal;
                this.client = probe;
                ticket = ++generation;
            }
        }
        if (!sameRunningChild && probe.isReady()) {
            synchronized (this) {
                if (ticket != generation || stoppedByUser) {
                    return false;
                }
                attached = true;
            }
            logger.info("Attached to running Agent Hub at {}", probe.baseUrl());
            populateAttachedPanel();
            notifyStarted();
            syncTrackedProjects();
            ensureEventStreamRunning();
            return true;
        }

        if (!canSpawnLocal) {
            logger.warn("Remote or HTTPS Agent Hub at {} is not reachable; skipping local process launch.",
                    targetBaseUrl);
            return false;
        }

        String home = System.getProperty("smile.home", ".");
        Path homePath = Path.of(home).toAbsolutePath().normalize();
        Path jar = Hub.findQuarkusJar(home);
        if (!Files.isRegularFile(jar)) {
            logger.error("Agent Hub runner JAR not found at {}. Build it with ./gradlew :hub:copyHubToStudio", jar);
            return false;
        }

        Path botWorkspace = homePath.resolve("bot");
        try {
            Files.createDirectories(botWorkspace);
        } catch (Exception ex) {
            logger.warn("Could not create bot workspace {}: {}", botWorkspace, ex.getMessage());
        }

        Path logFile = botWorkspace.resolve("hub.log");
        Process child;
        synchronized (this) {
            if (ticket != generation || stoppedByUser) {
                return false;
            }
            panel.start(Serve.javaExecutable(),
                    "--add-opens", "java.base/java.lang=ALL-UNNAMED",
                    "--add-opens", "java.base/java.nio=ALL-UNNAMED",
                    "--enable-native-access", "ALL-UNNAMED",
                    "-Dsmile.home=" + homePath,
                    "-Dquarkus.profile=local",
                    "-Dhub.agent.workspace=" + botWorkspace,
                    "-Dhub.admin.token=" + targetToken,
                    "-Dquarkus.http.host=" + targetHost,
                    "-Dquarkus.http.port=" + targetPort,
                    "-Dquarkus.log.file.enable=true",
                    "-Dquarkus.log.file.path=" + logFile,
                    "-jar", jar.toString());
            child = panel.getProcess();
            process = child;
            attached = false;
            writePidFile(botWorkspace.resolve("hub.pid"), child);
        }
        notifyStarted();

        boolean ready = awaitReady(child, probe, ticket);
        if (ready && isGenerationCurrent(ticket)) {
            syncTrackedProjects();
            ensureEventStreamRunning();
            return true;
        }
        return false;
    }

    /**
     * Populates {@link #panel} with recent log lines from {@code ${smile.home}/bot/hub.log}
     * (when available) and an attachment status banner when connected to an already-running
     * Agent Hub process.
     */
    private void populateAttachedPanel() {
        if (panel.getProcess() != null && panel.getProcess().isAlive()) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        try {
            Path logFile = Path.of(System.getProperty("smile.home", ".")).toAbsolutePath().normalize()
                    .resolve("bot").resolve("hub.log");
            if (Files.isRegularFile(logFile)) {
                List<String> lines = Files.readAllLines(logFile);
                int start = Math.max(0, lines.size() - 200);
                for (int i = start; i < lines.size(); i++) {
                    sb.append(lines.get(i)).append('\n');
                }
            }
        } catch (Exception ignored) {
        }
        String url = baseUrl();
        if (url != null) {
            sb.append("[Agent Hub] Attached to running Agent Hub at ").append(url).append('\n');
        }
        panel.setMessage(sb.toString());
    }

    private static void writePidFile(Path pidFile, Process proc) {
        if (proc == null) {
            return;
        }
        try {
            Files.writeString(pidFile, Long.toString(proc.pid()));
        } catch (Exception ignored) {
        }
    }

    /**
     * Syncs tracked Studio projects from {@code ${smile.home}/conf/projects.json}
     * to the running Agent Hub.
     */
    public void syncTrackedProjects() {
        HubClient c = client();
        if (c == null || !c.isReady()) {
            return;
        }
        try {
            c.syncProjects(ProjectsConfig.load().projects());
        } catch (Exception ex) {
            logger.debug("Could not sync tracked projects to Agent Hub: {}", ex.getMessage());
        }
    }

    private synchronized boolean isGenerationCurrent(long ticket) {
        return ticket == generation && !stoppedByUser;
    }

    private boolean awaitReady(Process child, HubClient probe, long ticket) {
        long deadline = System.currentTimeMillis() + READY_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (!isGenerationCurrent(ticket)) {
                return false;
            }
            if (child == null || !child.isAlive()) {
                logger.error("Agent Hub exited before becoming ready");
                return false;
            }
            if (probe.isReady()) {
                return true;
            }
            try {
                Thread.sleep(READY_POLL_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        logger.error("Agent Hub did not become ready within {}", READY_TIMEOUT);
        return false;
    }

    /** Stops the managed local Agent Hub process and the background SSE listener. */
    public void stop() {
        Process child;
        String stopHost;
        int stopPort;
        boolean stopRemoteOrHttps;
        boolean wasRunning;
        synchronized (this) {
            stoppedByUser = true;
            generation++;
            wasRunning = process != null || panel.getProcess() != null || attached;
            attached = false;
            child = process;
            process = null;
            stopHost = this.host;
            stopPort = this.port;
            stopRemoteOrHttps = this.remoteOrHttps;
        }
        stopEventStream();
        panel.stop();
        if (child != null) {
            child.descendants().forEach(ProcessHandle::destroy);
            child.destroy();
        } else if (!stopRemoteOrHttps && isLocalHost(stopHost) && stopPort > 0) {
            wasRunning |= stopLocalHubProcess(stopPort, wasRunning);
        }
        if (child != null || (!stopRemoteOrHttps && isLocalHost(stopHost) && wasRunning)) {
            deletePidFile();
        }
        if (wasRunning) {
            notifyStopped();
        }
    }

    private static boolean isLocalHost(String h) {
        return smile.studio.LocalHosts.isLocalHost(h);
    }

    private static void deletePidFile() {
        try {
            Path pidFile = Path.of(System.getProperty("smile.home", ".")).toAbsolutePath().normalize()
                    .resolve("bot").resolve("hub.pid");
            Files.deleteIfExists(pidFile);
        } catch (Exception ignored) {
        }
    }

    private static boolean stopLocalHubProcess(int port, boolean useNetstatFallback) {
        long currentPid = ProcessHandle.current().pid();
        ProcessHandle target = findHubProcessFromPidFile(port, currentPid);
        if (target == null) {
            target = findHubProcessByCommandLine(port, currentPid);
        }
        if (target == null && useNetstatFallback && smile.util.OS.isWindows()) {
            target = findHubProcessByWindowsNetstat(port, currentPid);
        }
        if (target == null || !target.isAlive()) {
            return false;
        }
        target.descendants().forEach(ProcessHandle::destroy);
        target.destroy();
        try {
            target.onExit().get(2, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception ex) {
            target.descendants().forEach(ProcessHandle::destroyForcibly);
            target.destroyForcibly();
        }
        return true;
    }

    private static ProcessHandle findHubProcessFromPidFile(int port, long currentPid) {
        try {
            Path pidFile = Path.of(System.getProperty("smile.home", ".")).toAbsolutePath().normalize()
                    .resolve("bot").resolve("hub.pid");
            if (!Files.isRegularFile(pidFile)) {
                return null;
            }
            long pid = Long.parseLong(Files.readString(pidFile).trim());
            if (pid <= 0 || pid == currentPid) {
                return null;
            }
            return ProcessHandle.of(pid)
                    .filter(ProcessHandle::isAlive)
                    .filter(ph -> isHubProcess(ph, port))
                    .orElse(null);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static ProcessHandle findHubProcessByCommandLine(int port, long currentPid) {
        return ProcessHandle.allProcesses()
                .filter(ph -> ph.pid() != currentPid && ph.isAlive())
                .filter(ph -> isHubProcess(ph, port))
                .findFirst()
                .orElse(null);
    }

    private static boolean isHubProcess(ProcessHandle ph, int port) {
        return ph.info().commandLine()
                .map(cmd -> isHubCommandLine(cmd, port))
                .orElse(false);
    }

    private static boolean isHubCommandLine(String cmd, int port) {
        if (!cmd.contains("quarkus-run.jar") || !cmd.contains("hub")) {
            return false;
        }
        String key = "-Dquarkus.http.port=";
        int idx = cmd.indexOf(key);
        if (idx >= 0) {
            String expected = key + port;
            int end = idx + expected.length();
            return cmd.startsWith(expected, idx)
                    && (end == cmd.length() || !Character.isDigit(cmd.charAt(end)));
        }
        return port == StudioConfig.DEFAULT_HUB_PORT;
    }

    private static ProcessHandle findHubProcessByWindowsNetstat(int port, long currentPid) {
        String suffix = ":" + port;
        try {
            Process proc = new ProcessBuilder("netstat", "-ano", "-p", "tcp")
                    .redirectErrorStream(true)
                    .start();
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(proc.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith("TCP") || !trimmed.contains("LISTENING")) {
                        continue;
                    }
                    String[] parts = trimmed.split("\\s+");
                    if (parts.length >= 5 && parts[1].endsWith(suffix)) {
                        long pid = Long.parseLong(parts[4]);
                        if (pid > 0 && pid != currentPid) {
                            ProcessHandle ph = ProcessHandle.of(pid).orElse(null);
                            if (ph != null && ph.isAlive() && isJavaProcess(ph)
                                    && ph.info().commandLine().map(cmd -> isHubCommandLine(cmd, port)).orElse(true)) {
                                proc.destroy();
                                return ph;
                            }
                        }
                    }
                }
            } finally {
                proc.destroy();
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static boolean isJavaProcess(ProcessHandle ph) {
        return ph.info().command()
                .map(cmd -> cmd.toLowerCase(java.util.Locale.ROOT).contains("java"))
                .orElse(false);
    }

    private void notifyStarted() {
        SwingUtilities.invokeLater(() -> {
            for (Consumer<ProcessPanel> l : startListeners) {
                l.accept(panel);
            }
        });
    }

    private void notifyStopped() {
        SwingUtilities.invokeLater(() -> {
            for (Consumer<ProcessPanel> l : stopListeners) {
                l.accept(panel);
            }
        });
    }
}
