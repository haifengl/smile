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
package smile.studio;

import java.awt.*;
import java.awt.desktop.QuitStrategy;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BaseMultiResolutionImage;
import javax.swing.*;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.time.LocalDate;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.prefs.Preferences;

import com.formdev.flatlaf.*;
import com.formdev.flatlaf.fonts.jetbrains_mono.FlatJetBrainsMonoFont;
import com.formdev.flatlaf.util.SystemInfo;
import ioa.agent.identity.CommercialEntitlementException;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.oidc.OidcTokenManager;
import ioa.llm.client.LLM;
import ioa.llm.mcp.MCP;
import photos.sluice.secrets.SecretStore;
import org.fife.rsta.ui.search.FindDialog;
import org.fife.rsta.ui.search.ReplaceDialog;
import org.fife.rsta.ui.search.SearchEvent;
import org.fife.rsta.ui.search.SearchListener;
import org.fife.ui.rtextarea.SearchContext;
import smile.license.LicenseKey;
import smile.studio.license.LicenseDialog;
import smile.studio.license.LicenseState;
import smile.studio.license.LicenseStore;
import smile.studio.bot.HubClient;
import smile.studio.bot.HubManager;
import smile.studio.workspace.OpenFile;
import smile.studio.workspace.Workspace;
import smile.swing.Button;
import smile.swing.SmileUtilities.ActionIcons;
import smile.studio.notebook.Cell;
import smile.studio.notebook.Notebook;
import smile.util.lsp.LanguageService;
import static smile.swing.SmileUtilities.loadActionIcons;
import static smile.swing.SmileUtilities.loadFrameIcons;

/**
 * Smile Studio is an integrated development environment (IDE) for Smile.
 *
 * @author Haifeng Li
 */
public class SmileStudio extends JFrame implements SearchListener {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(SmileStudio.class);
    private static final ResourceBundle bundle = ResourceBundle.getBundle(SmileStudio.class.getName(), Locale.getDefault());
    /** Application preference and configuration. */
    private static final Preferences prefs = Preferences.userNodeForPackage(SmileStudio.class);
    /** Tiered credential store for API keys and secrets. */
    private static final SecretStore secrets = SecretStore.forApplication("SmileStudio")
            .inNamespace("ai.smile.studio")
            .withEnvironmentOverride()
            .withCredentialFilesIn(Path.of(System.getProperty("user.home"), ".smile", "credentials"))
            .open();
    /** The key for auto save preference. */
    private static final String AUTO_SAVE_KEY = "autoSave";
    /** Client pool and available models. Reloaded on the EDT when settings change. */
    private static final LlmServices llmServices = new LlmServices();
    /** Application frame icons in different sizes, for the title bar and task switcher. */
    private BaseMultiResolutionImage frameIcons;
    private final JMenuBar menuBar = new JMenuBar();
    private final JToolBar toolBar = new JToolBar();
    private final StatusBar statusBar = new StatusBar();
    private final FindDialog findDialog = new FindDialog(this, this);
    private final ReplaceDialog replaceDialog = new ReplaceDialog(this, this);
    private final Workspace workspace;
    private final LicenseStore licenseStore = new LicenseStore(prefs, secrets);
    private LicenseState licenseState;
    /** Kept as a field so {@code requestExit} can stop it before shutdown. */
    private AutoSaveAction autoSaveAction;
    /** Coordinates bounded parallel teardown off the EDT and handles SIGTERM. */
    private final StudioShutdown shutdown = new StudioShutdown();
    private final javax.swing.Timer serveProbeTimer;
    private final javax.swing.Timer hubBadgeTimer;
    /** Tracks Enterprise SSO profiles with an open non-modal re-authentication prompt. */
    private final Set<String> activeSsoReauthPrompts = ConcurrentHashMap.newKeySet();
    private final Consumer<OidcTokenManager.SessionStatusEvent> ssoStatusListener = this::onOidcSessionStatus;
    /** Re-entry guard for {@link #requestExit()} on the Swing EDT. */
    private boolean exiting;

    /**
     * Constructor.
     */
    public SmileStudio() {
        super(bundle.getString("AppName"));
        setFrameIcon();
        setJMenuBar(menuBar);
        // Tie the properties of the two dialogs together (match case, regex, etc.).
        SearchContext context = findDialog.getSearchContext();
        replaceDialog.setSearchContext(context);

        // Register the commercial entitlement host bridge before initializing OIDC-capable services.
        EnterpriseEntitlement.registerHostProvider(() -> licenseStore.load().isCommercialEntitled());
        OidcTokenManager.getInstance().addStatusListener(ssoStatusListener);

        // Initialize LLM clients on the EDT so error dialogs run on the right thread.
        llmServices.reload(prefs, secrets);

        // Assign workspace before initMenuAndToolBar() so that AutoSaveAction,
        // whose timer lives on the workspace's auto saver, is never handed a null
        // reference — including from the deferred doClick() that restores the
        // persisted menu state.
        Path cwd = Path.of(System.getProperty("user.dir"));
        workspace = new Workspace(cwd);
        initMenuAndToolBar();

        statusBar.setOnLicenseClick(() -> openLicenseDialog(false));
        statusBar.setOnBotClick(() -> {
            if (statusBar.pendingApprovals() > 0) {
                if (statusBar.isHubRunning() || HubManager.getInstance().isRunning()) {
                    workspace.openAgentHubTab(false);
                }
                workspace.openBotActivity(0);
            } else if (statusBar.isHubRunning() || HubManager.getInstance().isRunning()) {
                workspace.openAgentHubTab(true);
            } else {
                workspace.openBotActivity(0);
            }
        });
        applyLicenseState(licenseStore.load());

        JPanel contentPane = new JPanel(new BorderLayout());
        // Don't show toolbar to reduce UI clutter.
        //if (SystemInfo.isMacOS) contentPane.add(toolBar, BorderLayout.NORTH);
        // Enabling apple.awt.fullWindowContent intentionally forces the content pane
        // to extend entirely behind the title bar area.
        if (SystemInfo.isMacFullWindowContentSupported) {
            // Without a toolbar, add 30px top padding pushes the content below the title bar area
            contentPane.setBorder(BorderFactory.createEmptyBorder(30, 0, 0, 0));
        }
        contentPane.add(workspace, BorderLayout.CENTER);
        contentPane.add(statusBar, BorderLayout.SOUTH);
        setContentPane(contentPane);

        // Register all subsystem teardown tasks under a single coordinated shutdown
        // handler shared between normal GUI exit and external termination signals.
        shutdown.register("workspace", workspace::shutdown);
        shutdown.register("serve", () -> ServeManager.getInstance().stop());
        shutdown.register("hub", () -> {
            if (StudioConfig.agentHub().keepAliveOnExit()) {
                HubManager.getInstance().stopEventStream();
            } else {
                HubManager.getInstance().stop();
            }
        });
        shutdown.register("sso", () -> OidcTokenManager.getInstance().removeStatusListener(ssoStatusListener));
        shutdown.register("lsp", LanguageService::closeAll);
        shutdown.register("mcp", MCP::close);
        shutdown.installJvmHook(StudioShutdown.DEFAULT_TIMEOUT);

        // Starts the Ty server in a background thread.
        shutdown.trackStarter(Thread.ofPlatform().name("ty-server-starter").daemon(true).start(() -> {
            try {
                if (shutdown.isShuttingDown()) return;
                var handler = new LspServerNotificationHandler("Ty", statusBar);
                var ty = LanguageService.of(cwd, "ty server");
                ty.start(handler, null);
                if (ty.isInitialized()) {
                    if (shutdown.isShuttingDown()) {
                        ty.close();
                    } else {
                        LanguageService.put("python", ty);
                    }
                }
            } catch (Exception ex) {
                if (!shutdown.isShuttingDown()) {
                    logger.error("Failed to start Ty server: {}", ex.getMessage());
                }
            }
        }));

        // Starts the JDT LS server in a background thread.
        if (Files.exists(Path.of(System.getProperty("smile.home"), "jdtls"))) {
            shutdown.trackStarter(Thread.ofPlatform().name("jdt-server-starter").daemon(true).start(() -> {
                try {
                    if (shutdown.isShuttingDown()) return;
                    var handler = new LspServerNotificationHandler("JDT", statusBar);
                    var command = (SystemInfo.isWindows ? "cmd.exe /c " : "bash -c ")
                            + System.getProperty("smile.home") + "/jdtls/bin/jdtls";
                    var jdtls = LanguageService.of(cwd, command);
                    jdtls.start(handler, getJtdInitOptions());
                    if (jdtls.isInitialized()) {
                        if (shutdown.isShuttingDown()) {
                            jdtls.close();
                        } else {
                            LanguageService.put("java", jdtls);
                        }
                    }
                } catch (Exception ex) {
                    if (!shutdown.isShuttingDown()) {
                        logger.error("Failed to start JDT LS server: {}", ex.getMessage());
                    }
                }
            }));
        }

        // Load enabled plugins before MCP starts: the loader stages subagents and
        // computes the effective MCP fragment paths. It never runs plugin code.
        var pluginLoader = smile.studio.plugin.PluginLoader.bootstrapShared(cwd);

        // Starts MCP services in background
        shutdown.trackStarter(Thread.ofPlatform().name("mcp-service-starter").daemon(true).start(() -> {
            try {
                var handler = new McpServerNotificationHandler(statusBar);
                List<Path> configs = new ArrayList<>();
                configs.add(Path.of(System.getProperty("smile.home"), "conf", "mcp.json"));
                configs.add(ioa.agent.ConfigPaths.userConfigDir().resolve("mcp.json"));
                configs.add(Path.of(System.getProperty("user.dir"), ".smile", "mcp.json"));
                // Plugin MCP servers: each fragment already carries `disabled: true`
                // on every server the user has not opted into, so ioa skips them.
                configs.addAll(pluginLoader.mcpFragments());
                for (Path config : configs) {
                    if (shutdown.isShuttingDown()) {
                        MCP.close();
                        return;
                    }
                    if (Files.exists(config)) {
                        MCP.connect(config, handler);
                    }
                }
                if (shutdown.isShuttingDown()) {
                    MCP.close();
                }
            } catch (Throwable ex) {
                if (!shutdown.isShuttingDown()) {
                    logger.error("Failed to start MCP services: {}", ex.getMessage());
                }
            }
        }));

        // Optionally start the shared inference service (conf/studio.json).
        // Only start when there is actually a model or LLM to serve: a service with an
        // empty catalog has nothing to do, and the user can start it later from
        // the Inference menu or by double-clicking a model in the Kernel tree.
        var inference = StudioConfig.inferenceServer();
        if (inference.autoStart()) {
            var modelPath = Path.of(inference.modelPath());
            boolean hasModelPath = Files.exists(modelPath);
            boolean hasLlm = !inference.llm().isBlank();
            if (!hasModelPath && !hasLlm) {
                logger.info("Not auto-starting the inference service: model path '{}' does not exist and no llm is configured",
                        modelPath);
            } else {
                shutdown.trackStarter(Thread.ofPlatform().name("serve-autostart").daemon(true).start(() -> {
                    if (shutdown.isShuttingDown()) return;
                    var manager = ServeManager.getInstance();
                    if (!manager.start(inference.host(), inference.port(), inference.llm())) {
                        logger.error("Failed to auto-start the inference service");
                        return;
                    }
                    // Never load into an engine Studio merely attached to: it belongs
                    // to another session or user, and the drift dialog explains the
                    // mismatch rather than mutating someone else's catalog.
                    if (hasModelPath && !manager.isAttached() && !shutdown.isShuttingDown()) {
                        try {
                            manager.loadModel(inference.modelPath());
                        } catch (Exception ex) {
                            logger.error("Failed to load model '{}': {}", inference.modelPath(), ex.getMessage());
                        }
                    }
                    if (!shutdown.isShuttingDown()) {
                        workspace.explorer().refreshLoadedModelIdsAsync();
                    }
                }));
            }
        }

        var hubCfg = StudioConfig.agentHub();
        if (hubCfg.autoStart()) {
            shutdown.trackStarter(Thread.ofPlatform().name("hub-autostart").daemon(true).start(() -> {
                if (shutdown.isShuttingDown()) return;
                var manager = HubManager.getInstance();
                try {
                    if (!manager.start(hubCfg)) {
                        if (!shutdown.isShuttingDown()) {
                            logger.error("Failed to auto-start Agent Hub");
                        }
                    }
                } catch (CommercialEntitlementException ex) {
                    logger.warn("Agent Hub Enterprise OIDC auto-start skipped: {}", ex.getMessage());
                    return;
                }
                if (!shutdown.isShuttingDown()) {
                    SwingUtilities.invokeLater(() -> {
                        workspace.botExplorer().refresh();
                        workspace.openBotActivity(0);
                    });
                }
            }));
        }

        // Periodically reconcile the inference service with reality: attach to an
        // engine started elsewhere (another Studio, `smile serve`, a container) and
        // detach when it goes away. Attachment never steals focus.
        serveProbeTimer = new javax.swing.Timer(10000, e ->
                Thread.ofPlatform().name("serve-probe").daemon(true).start(() -> {
                    var manager = ServeManager.getInstance();
                    boolean before = manager.isRunning();
                    manager.probe();
                    if (!before && manager.isRunning()) {
                        workspace.explorer().refreshLoadedModelIdsAsync();
                        warnOnDrift();
                    }
                }));
        serveProbeTimer.setInitialDelay(3000);
        serveProbeTimer.start();

        // Periodically poll Agent Hub status & pending approvals for the status bar badge,
        // and also update immediately on Agent Hub Server-Sent Events.
        Runnable updateHubBadge = () -> Thread.ofPlatform().name("hub-badge-poll").daemon(true).start(() -> {
            if (shutdown.isShuttingDown()) return;
            var manager = HubManager.getInstance();
            final boolean running;
            final int pending;
            try {
                var client = manager.client();
                running = client.isReady();
                if (running && !shutdown.isShuttingDown()) {
                    manager.attachIfRunning();
                    client.maybeAutoOpenMorningPortal(SmileStudio.this);
                }
                pending = running ? client.getOverview().pendingApprovalCount() : 0;
            } catch (CommercialEntitlementException ex) {
                logger.warn("Agent Hub Enterprise OIDC polling skipped: {}", ex.getMessage());
                if (!shutdown.isShuttingDown()) {
                    SwingUtilities.invokeLater(() -> statusBar.updateBotBadge(false, 0));
                }
                return;
            }
            if (!shutdown.isShuttingDown()) {
                SwingUtilities.invokeLater(() -> statusBar.updateBotBadge(running, pending));
            }
        });
        HubManager.getInstance().addEventListener(ev -> {
            updateHubBadge.run();
            if (ev != null && "SSO_REAUTH_REQUIRED".equals(ev.type())) {
                promptSsoReauth(ev.botId());
            }
        });
        hubBadgeTimer = new javax.swing.Timer(10000, e -> updateHubBadge.run());
        hubBadgeTimer.setInitialDelay(3000);
        hubBadgeTimer.start();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                requestExit();
            }

            @Override
            public void windowOpened(WindowEvent e) {
                // JSplitPane.setDividerLocation() set the location based on
                // current pane size. We should set it after window is opened.
                workspace.setDividerLocation(0.55);
                // Invoke later so that splitPane.invalidate() be done
                SwingUtilities.invokeLater(() -> {
                    workspace.project().setDividerLocation(0.2);
                    if (licenseState != null && licenseState.requiresStartupAttestation(LocalDate.now())) {
                        openLicenseDialog(true);
                    }
                });
            }
        });
    }

    /**
     * Performs a two-phase application exit:
     * <ol>
     *   <li>Phase 1 (EDT): prompts to save all dirty files without tearing down any
     *       tabs/kernels yet, persists open-file paths once confirmed, stops Swing
     *       timers, and immediately hides and disposes the window.</li>
     *   <li>Phase 2 (off EDT): delegates bounded parallel teardown of workspace,
     *       services, LSP, and MCP to {@link StudioShutdown}.</li>
     * </ol>
     */
    private void requestExit() {
        if (exiting) {
            return;
        }
        exiting = true;

        if (!workspace.confirmAndSaveAll()) {
            exiting = false;
            return;
        }

        workspace.saveOpenFilePaths();

        workspace.autoSaver().stop();
        hubBadgeTimer.stop();
        serveProbeTimer.stop();
        statusBar.stop();

        findDialog.dispose();
        replaceDialog.dispose();
        setVisible(false);
        dispose();

        shutdown.exitAsync(StudioShutdown.DEFAULT_TIMEOUT);
    }

    /**
     * Returns the Studio license store.
     *
     * @return the license store.
     */
    public LicenseStore licenseStore() {
        return licenseStore;
    }

    /**
     * Opens the modal {@link LicenseDialog} and applies the resulting {@link LicenseState}
     * to the window title and status bar badge.
     *
     * @param startupGate true when opened automatically during startup because attestation is required.
     * @return the updated {@link LicenseState}.
     */
    public LicenseState openLicenseDialog(boolean startupGate) {
        LicenseState current = licenseStore.load();
        LicenseDialog dialog = new LicenseDialog(this, licenseStore, current, startupGate);
        dialog.setVisible(true);
        applyLicenseState(dialog.resultState());
        return licenseState;
    }

    /**
     * Updates the active {@link LicenseState}, window title bar, and right-hand status bar badge.
     *
     * @param state the resolved license state.
     */
    private void applyLicenseState(LicenseState state) {
        this.licenseState = Objects.requireNonNull(state, "state");
        LocalDate today = LocalDate.now();
        String appName = bundle.getString("AppName");
        String title = switch (state.mode()) {
            case COMMERCIAL_LICENSED -> state.key()
                    .map(k -> MessageFormat.format(bundle.getString("TitleLicensed"), appName, k.customer()))
                    .orElseGet(() -> MessageFormat.format(bundle.getString("TitleEvaluation"), appName));
            case COMMERCIAL_TRIAL -> MessageFormat.format(
                    bundle.getString("TitleTrial"),
                    appName,
                    state.trialDaysRemaining(today));
            default -> MessageFormat.format(bundle.getString("TitleEvaluation"), appName);
        };
        setTitle(title);
        statusBar.setLicenseState(state, today);
    }

    /**
     * Formats the human-readable license status line displayed in {@code Help -> About}.
     *
     * @param state the active license state.
     * @param today the date used to compute remaining days.
     * @return localized license summary string.
     */
    private String formatAboutLicenseStatus(LicenseState state, LocalDate today) {
        if (state == null) {
            return bundle.getString("AboutStatusEvaluation");
        }
        return switch (state.mode()) {
            case COMMERCIAL_LICENSED -> {
                if (state.key().isPresent()) {
                    LicenseKey k = state.key().get();
                    yield MessageFormat.format(
                            bundle.getString("AboutStatusLicensed"),
                            k.customer(),
                            k.tier().name(),
                            k.seats(),
                            k.expiresAt().toString());
                }
                yield bundle.getString("AboutStatusEvaluation");
            }
            case COMMERCIAL_TRIAL -> {
                long daysLeft = state.trialDaysRemaining(today);
                String expStr = state.trialExpiresAt().map(LocalDate::toString).orElse("");
                yield MessageFormat.format(bundle.getString("AboutStatusTrial"), daysLeft, expStr);
            }
            default -> bundle.getString("AboutStatusEvaluation");
        };
    }

    private Map<String, Object> getJtdInitOptions() {
        // 1. Construct the absolute glob pattern for your app's lib directory
        // Using forward slashes works consistently across JDTLS target platforms
        var smileHome = System.getProperty("smile.home");
        String libGlobPattern = smileHome.replace("\\", "/") + "/lib/*.jar";
        // 2. Build the settings structure
        var referencedLibraries = List.of(libGlobPattern);
        // Disable automatic build file generation and supply local Jars
        var projectSettings = Map.of("referencedLibraries", referencedLibraries);
        // Optional settings for standalone script optimization
        Map<String, Object> formatSettings = new HashMap<>();
        formatSettings.put("enabled", true);

        var javaSettings = Map.of(
                "project", projectSettings,
                "format", formatSettings);
        var settings = Map.of("java", javaSettings);
        return Map.of("settings", settings);
    }

    /**
     * Returns the application preference and configuration.
     * @return the application preference and configuration.
     */
    public static Preferences preferences() {
        return prefs;
    }

    /**
     * Returns the application credential store for API keys and secrets.
     * @return the secret store.
     */
    public static SecretStore secrets() {
        return secrets;
    }

    /**
     * Sets the status in the StatusBar of the Studio containing the component.
     * @param comp the component that sets the status message.
     * @param status the status message.
     */
    public static void setStatus(Component comp, String status) {
        Runnable task = () -> {
            if (SwingUtilities.getWindowAncestor(comp) instanceof SmileStudio studio) {
                studio.statusBar.setStatus(status);
            }
        };
        if (SwingUtilities.isEventDispatchThread()) {
            task.run();
        } else {
            SwingUtilities.invokeLater(task);
        }
    }

    /**
     * Returns the status bar.
     * @return the status bar.
     */
    public StatusBar statusBar() {
        return statusBar;
    }

    /**
     * Returns the shared LLM services manager (client pool and model list).
     * @return the services manager.
     */
    public static LlmServices llmServices() {
        return llmServices;
    }

    /**
     * Returns the default service's LLM client if configured.
     * @return an LLM instance, or null.
     */
    public static LLM llm() {
        return llmServices.defaultClient();
    }

    /**
     * Reloads clients and available models from preferences.
     * Must be called on the Event Dispatch Thread.
     *
     * @return the default service's client, or {@code null} if none is configured.
     */
    public static LLM updateLLM() {
        llmServices.reload(prefs, secrets);
        return llmServices.defaultClient();
    }

    /**
     * Refreshes model/effort combos on every open agent CLI after settings change.
     */
    public static void refreshModelSelectors() {
        for (Window window : Window.getWindows()) {
            if (window instanceof SmileStudio studio) {
                studio.workspace.refreshAgentModelSelectors();
            }
        }
    }

    /**
     * Reloads LLM services from preferences. Prefer {@link #updateLLM()}.
     *
     * @return the default service's client, or {@code null}.
     * @deprecated use {@link #updateLLM()}.
     */
    @Deprecated
    public static LLM createLLM() {
        return updateLLM();
    }

    /**
     * Sets the icon images for the frame. The bitmaps are scaled with progressive
     * halving, so the small title-bar icon stays crisp instead of aliasing from a
     * single 256px reduction.
     */
    private void setFrameIcon() {
        frameIcons = loadFrameIcons(SmileStudio.class, "images/smile.png");
        if (frameIcons != null) {
            try {
                if (Taskbar.isTaskbarSupported()) {
                    Taskbar taskbar = Taskbar.getTaskbar();
                    if (taskbar.isSupported(Taskbar.Feature.ICON_IMAGE)) {
                        taskbar.setIconImage(frameIcons);
                    }
                }
            } catch (UnsupportedOperationException | SecurityException e) {
                logger.warn("Taskbar icon setting not supported on this platform.");
            }
            setIconImage(frameIcons);
        }
    }

    /** Initializes the menubar and the toolbar. */
    private void initMenuAndToolBar() {
        var newNotebook = new NewNotebookAction();
        var openFile = new OpenNotebookAction();
        var saveFile = new SaveNotebookAction();
        var saveAsFile = new SaveAsNotebookAction();
        autoSaveAction = new AutoSaveAction();
        var addCell = new AddCellAction();
        var runAll = new RunAllAction();
        var clearAll = new ClearAllAction();
        var restart = new RestartKernelAction();
        var stop = new StopAction();
        var settings = new SettingsAction();
        var plugins = new PluginsAction();
        var exit = new ExitAction();

        var autoSaveMenuItem = new JCheckBoxMenuItem(autoSaveAction);
        if (prefs.getBoolean(AUTO_SAVE_KEY, false)) {
            SwingUtilities.invokeLater(autoSaveMenuItem::doClick);
        }

        var darkThemeMenuItem = new JCheckBoxMenuItem(new DarkThemeAction());
        String currentTheme = prefs.get(SettingsDialog.UI_THEME_KEY, "Light");
        darkThemeMenuItem.setSelected("Dark".equalsIgnoreCase(currentTheme) || "Darcula".equalsIgnoreCase(currentTheme));

        JMenu fileMenu = new JMenu(bundle.getString("File"));
        fileMenu.add(new JMenuItem(newNotebook));
        fileMenu.add(new JMenuItem(openFile));
        fileMenu.add(new JMenuItem(saveFile));
        fileMenu.add(new JMenuItem(saveAsFile));
        fileMenu.add(autoSaveMenuItem);
        fileMenu.addSeparator();
        fileMenu.add(new JMenuItem(settings));
        fileMenu.add(new JMenuItem(plugins));
        fileMenu.add(darkThemeMenuItem);
        fileMenu.addSeparator();
        fileMenu.add(new JMenuItem(exit));
        menuBar.add(fileMenu);

        JMenu cellMenu = new JMenu(bundle.getString("Cell"));
        cellMenu.add(new JMenuItem(addCell));
        cellMenu.add(new JMenuItem(runAll));
        cellMenu.add(new JMenuItem(clearAll));
        cellMenu.add(new JMenuItem(restart));
        cellMenu.add(new JMenuItem(stop));
        menuBar.add(cellMenu);

        // Find and Replace work on the selected tab, notebook or plain text,
        // so they belong in a Find menu rather than the Cell menu.
        JMenu findMenu = new JMenu(bundle.getString("FindMenu"));
        findMenu.add(new JMenuItem(new ShowFindDialogAction()));
        findMenu.add(new JMenuItem(new ShowReplaceDialogAction()));
        menuBar.add(findMenu);

        JMenu inferenceMenu = new JMenu(bundle.getString("Inference"));
        inferenceMenu.add(new JMenuItem(new StartInferenceAction()));
        inferenceMenu.add(new JMenuItem(new StopInferenceAction()));
        inferenceMenu.add(new JMenuItem(new RestartInferenceAction()));
        inferenceMenu.addSeparator();
        inferenceMenu.add(new JMenuItem(new LoadModelAction()));
        inferenceMenu.add(new JMenuItem(new OpenInferenceUiAction()));
        inferenceMenu.addSeparator();
        inferenceMenu.add(new JMenuItem(new InferenceHealthAction()));
        inferenceMenu.add(new JMenuItem(new InferenceMetricsAction()));
        menuBar.add(inferenceMenu);

        JMenu hubMenu = new JMenu(bundle.getString("AgentHub"));
        hubMenu.add(new JMenuItem(new StartAgentHubAction()));
        hubMenu.add(new JMenuItem(new StopAgentHubAction()));
        hubMenu.add(new JMenuItem(new RestartAgentHubAction()));
        hubMenu.addSeparator();
        hubMenu.add(new JMenuItem(new ConfigureBotsAction()));
        hubMenu.add(new JMenuItem(new BotActivityAction()));
        hubMenu.add(createBotPagesMenu());
        hubMenu.addSeparator();
        hubMenu.add(new JMenuItem(new AgentHubHealthAction()));
        hubMenu.add(new JMenuItem(new AgentHubMetricsAction()));
        menuBar.add(hubMenu);

        JMenu helpMenu = new JMenu(bundle.getString("Help"));
        helpMenu.add(new JMenuItem(new TutorialAction()));
        helpMenu.add(new JMenuItem(new JavaDocAction()));
        helpMenu.addSeparator();
        helpMenu.add(new JMenuItem(new LicenseAction()));
        helpMenu.add(new JMenuItem(new AboutAction()));
        menuBar.add(helpMenu);

        // Don't allow the toolbar to be dragged and undocked
        toolBar.setFloatable(false);
        // Show a border only when the mouse hovers over a button
        toolBar.setRollover(true);
        toolBar.add(new Button(newNotebook));
        toolBar.add(new Button(openFile));
        toolBar.add(new Button(saveFile));
        toolBar.add(new Button(saveAsFile));
        toolBar.addSeparator();
        toolBar.add(new Button(addCell));
        toolBar.add(new Button(runAll));
        toolBar.add(new Button(clearAll));
        toolBar.add(new Button(restart));
        toolBar.add(new Button(stop));
    }

    @Override
    public String getSelectedText() {
        return workspace.selectedFile()
                .map(OpenFile::getSelectedText)
                .orElse(null);
    }

    @Override
    public void searchEvent(SearchEvent e) {
        var opt = workspace.selectedFile();
        if (opt.isEmpty()) {
            SwingUtilities.invokeLater(() ->
                    JOptionPane.showMessageDialog(
                            this,
                            bundle.getString("NoActiveFile"),
                            bundle.getString("Search"),
                            JOptionPane.INFORMATION_MESSAGE
                    ));
            return;
        }

        // The selected tab owns the search: a notebook searches every cell,
        // a plain text file searches its single editor.
        opt.get().searchEvent(e);
    }

    /** Opens the plugin marketplace panel. */
    private class PluginsAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/plugin.png");
        public PluginsAction() {
            super(bundle.getString("Plugins"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            var panel = new smile.studio.plugin.PluginPanel(
                    SmileStudio.this, workspace.cwd());
            panel.setVisible(true);
        }
    }

    private class NewNotebookAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/new.png");
        public NewNotebookAction() {
            super(bundle.getString("New"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
            int c = getToolkit().getMenuShortcutKeyMaskEx();
            putValue(ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_N, c));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            newNotebook();
        }
    }

    private class OpenNotebookAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/book.png");
        public OpenNotebookAction() {
            super(bundle.getString("Open"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
            int c = getToolkit().getMenuShortcutKeyMaskEx();
            putValue(ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_O, c));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.openFile();
        }
    }

    private class SaveNotebookAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/save.png");
        public SaveNotebookAction() {
            super(bundle.getString("Save"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
            int c = getToolkit().getMenuShortcutKeyMaskEx();
            putValue(ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_S, c));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.selectedFile().ifPresent(file -> workspace.saveFile(file, false));
        }
    }

    private class SaveAsNotebookAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/save-as.png");
        public SaveAsNotebookAction() {
            super(bundle.getString("SaveAs"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.selectedFile().ifPresent(file -> workspace.saveFile(file, true));
        }
    }

    private class AutoSaveAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/refresh.png");
        public AutoSaveAction() {
            super(bundle.getString("AutoSave"));
            // Without icon, menu items won't align well on Mac.
            // However, FlatLaf won't show check mark on Windows
            // if we set the icon.
            if (SystemInfo.isMacFullWindowContentSupported) {
                icons.applyTo(this);
            }
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            if (e.getSource() instanceof JCheckBoxMenuItem autoSave) {
                prefs.putBoolean(AUTO_SAVE_KEY, autoSave.isSelected());
                if (autoSave.isSelected()) {
                    workspace.autoSaver().start();
                } else {
                    workspace.autoSaver().stop();
                }
            }
        }
    }

    private static class DarkThemeAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/themes.png");
        public DarkThemeAction() {
            super(bundle.getString("DarkTheme"));
            // Without icon, menu items won't align well on Mac.
            // However, FlatLaf won't show check mark on Windows
            // if we set the icon.
            if (SystemInfo.isMacFullWindowContentSupported) {
                icons.applyTo(this);
            }
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            if (e.getSource() instanceof JCheckBoxMenuItem darkTheme) {
                boolean dark = darkTheme.isSelected();
                prefs.put(SettingsDialog.UI_THEME_KEY, dark ? "Dark" : "Light");
                try {
                    if (dark) {
                        UIManager.setLookAndFeel(new FlatDarculaLaf());
                    } else {
                        UIManager.setLookAndFeel(new FlatIntelliJLaf());
                    }
                    FlatLaf.updateUI();
                } catch (UnsupportedLookAndFeelException ex) {
                    logger.error("Failed to setup L&F: {}", ex.getMessage());
                }
            }
        }
    }

    private class AddCellAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/add.png");
        public AddCellAction() {
            super(bundle.getString("AddCell"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            var focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            Cell insertAfter = (Cell) SwingUtilities.getAncestorOfClass(Cell.class, focus);
            workspace.notebook().ifPresent(book -> book.addCell(insertAfter));
        }
    }

    private class RunAllAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/workflow.png");
        public RunAllAction() {
            super(bundle.getString("RunAll"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.notebook().ifPresent(Notebook::runAllCells);
        }
    }

    private class ClearAllAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/trash.png");
        public ClearAllAction() {
            super(bundle.getString("ClearAll"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.notebook().ifPresent(Notebook::clearAllOutputs);
        }
    }

    private class StopAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/cancel.png");
        public StopAction() {
            super(bundle.getString("Stop"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.notebook().ifPresent(Notebook::stop);
        }
    }

    private class RestartKernelAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/refresh.png");
        public RestartKernelAction() {
            super(bundle.getString("RestartKernel"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            int option = JOptionPane.showConfirmDialog(
                    SmileStudio.this,
                    bundle.getString("RestartKernelMessage"),
                    bundle.getString("RestartKernelTitle"),
                    JOptionPane.OK_CANCEL_OPTION,
                    JOptionPane.WARNING_MESSAGE
            );

            if (option == JOptionPane.OK_OPTION) {
                workspace.restart();
                statusBar.setStatus(bundle.getString("RestartKernelDone"));
            }
        }
    }

    /** Starts the shared inference service on a background thread. */
    private class StartInferenceAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/start.png");
        public StartInferenceAction() {
            super(bundle.getString("StartInference"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            var config = StudioConfig.inferenceServer();
            Thread.ofPlatform().name("serve-start").daemon(true).start(() -> {
                var manager = ServeManager.getInstance();
                boolean ok = manager.start(config.host(), config.port(), config.llm());
                boolean attached = ok && manager.isAttached();
                workspace.explorer().refreshLoadedModelIdsAsync();
                if (attached) {
                    warnOnDrift();
                }
                SwingUtilities.invokeLater(() -> statusBar.setStatus(ok
                        ? MessageFormat.format(bundle.getString(
                                attached ? "InferenceAttached" : "InferenceStarted"),
                                manager.baseUrl())
                        : bundle.getString("InferenceStartFailed")));
            });
        }
    }

    /** Stops the shared inference service. */
    private class StopInferenceAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/stop.png");
        public StopInferenceAction() {
            super(bundle.getString("StopInference"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            Thread.ofPlatform().name("serve-stop").daemon(true).start(() -> {
                ServeManager.getInstance().stop();
                workspace.explorer().refreshLoadedModelIdsAsync();
                SwingUtilities.invokeLater(() ->
                        statusBar.setStatus(bundle.getString("InferenceStopped")));
            });
        }
    }

    /** Restarts the shared inference service. */
    private class RestartInferenceAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/restart.png");
        public RestartInferenceAction() {
            super(bundle.getString("RestartInference"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            var config = StudioConfig.inferenceServer();
            Thread.ofPlatform().name("serve-restart").daemon(true).start(() -> {
                var manager = ServeManager.getInstance();
                manager.stop();
                boolean ok = manager.start(config.host(), config.port(), config.llm());
                workspace.explorer().refreshLoadedModelIdsAsync();
                SwingUtilities.invokeLater(() -> statusBar.setStatus(ok
                        ? java.text.MessageFormat.format(bundle.getString("InferenceStarted"),
                                manager.baseUrl())
                        : bundle.getString("InferenceStartFailed")));
            });
        }
    }

    /** Prompts for a model file (.sml or .onnx), loads it into the inference service, and opens the Web UI. */
    private class LoadModelAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/deep-learning.png");
        public LoadModelAction() {
            super(bundle.getString("LoadModel"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            var chooser = new com.formdev.flatlaf.util.SystemFileChooser();
            chooser.setCurrentDirectory(workspace.cwd().toFile());
            chooser.setDialogTitle(bundle.getString("LoadModel"));
            chooser.setFileFilter(new com.formdev.flatlaf.util.SystemFileChooser.FileNameExtensionFilter(
                    "SMILE & ONNX Models (*.sml, *.onnx)", "sml", "onnx"));
            if (chooser.showOpenDialog(SmileStudio.this) == com.formdev.flatlaf.util.SystemFileChooser.APPROVE_OPTION
                    && chooser.getSelectedFile() != null) {
                workspace.explorer().openModelInWebUi(chooser.getSelectedFile().toPath());
            }
        }
    }

    /** Opens the inference service health endpoint in the browser. */
    private class InferenceHealthAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/heart-beat.png");
        public InferenceHealthAction() {
            super(bundle.getString("InferenceHealth"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openInferencePage("/q/health");
        }
    }

    /** Opens the inference service metrics endpoint in the browser. */
    private class InferenceMetricsAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/metrics.png");
        public InferenceMetricsAction() {
            super(bundle.getString("InferenceMetrics"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openInferencePage("/q/metrics");
        }
    }

    /** Opens the inference service web UI in the browser. */
    private class OpenInferenceUiAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/internet.png");
        public OpenInferenceUiAction() {
            super(bundle.getString("OpenInferenceUI"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openInferencePage("");
        }
    }

    /**
     * Warns when Studio attached to an engine that is not serving the configured
     * model. Users rarely read the process panel, so a mismatch is surfaced as a
     * dialog. Studio never loads or replaces models in an engine it did not start.
     */
    private void warnOnDrift() {
        var manager = ServeManager.getInstance();
        if (!manager.isAttached()) {
            return;
        }
        String configured = StudioConfig.inferenceServer().llm();
        var loadedModels = manager.client().fetchModels();
        var warning = ServeSupport.driftWarningForCatalog(loadedModels, configured);
        if (warning.isEmpty()) {
            return;
        }
        String loaded = String.join(", ", loadedModels.orElse(List.of()));
        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                this,
                MessageFormat.format(bundle.getString("InferenceDriftMessage"),
                        manager.baseUrl(),
                        warning.get(),
                        loaded.isEmpty() ? bundle.getString("InferenceNoModels") : loaded),
                bundle.getString("InferenceDriftTitle"),
                JOptionPane.WARNING_MESSAGE));
    }

    /**
     * Opens a path on the running inference service in the default browser.
     *
     * @param path the path to append to the base URL (may be empty).
     */
    private void openInferencePage(String path) {
        String base = ServeManager.getInstance().baseUrl();
        if (base == null) {
            JOptionPane.showMessageDialog(this, bundle.getString("InferenceNotRunning"),
                    bundle.getString("Inference"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI.create(base + path));
            }
        } catch (Exception ex) {
            logger.error("Failed to open browser: {}", ex.getMessage());
        }
    }

    private class StartAgentHubAction extends AbstractAction {
        public StartAgentHubAction() {
            super(bundle.getString("StartAgentHub"), StartInferenceAction.icons.small());
            putValue(LARGE_ICON_KEY, StartInferenceAction.icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            Thread.ofPlatform().name("hub-start").daemon(true).start(() -> {
                boolean ok = HubManager.getInstance().start();
                SwingUtilities.invokeLater(() -> {
                    if (ok) {
                        workspace.openAgentHubTab(true);
                    }
                    workspace.botExplorer().refresh();
                    statusBar.setStatus(ok
                            ? MessageFormat.format(bundle.getString("AgentHubStarted"),
                                    HubManager.getInstance().baseUrl())
                            : bundle.getString("AgentHubStartFailed"));
                });
            });
        }
    }

    private class StopAgentHubAction extends AbstractAction {
        public StopAgentHubAction() {
            super(bundle.getString("StopAgentHub"), StopInferenceAction.icons.small());
            putValue(LARGE_ICON_KEY, StopInferenceAction.icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            Thread.ofPlatform().name("hub-stop").daemon(true).start(() -> {
                HubManager.getInstance().stop();
                SwingUtilities.invokeLater(() -> {
                    workspace.botExplorer().refresh();
                    statusBar.setStatus(bundle.getString("AgentHubStopped"));
                });
            });
        }
    }

    private class RestartAgentHubAction extends AbstractAction {
        public RestartAgentHubAction() {
            super(bundle.getString("RestartAgentHub"), RestartInferenceAction.icons.small());
            putValue(LARGE_ICON_KEY, RestartInferenceAction.icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            Thread.ofPlatform().name("hub-restart").daemon(true).start(() -> {
                var manager = HubManager.getInstance();
                manager.stop();
                boolean ok = manager.start();
                SwingUtilities.invokeLater(() -> {
                    if (ok) {
                        workspace.openAgentHubTab(true);
                    }
                    workspace.botExplorer().refresh();
                    statusBar.setStatus(ok
                            ? MessageFormat.format(bundle.getString("AgentHubStarted"),
                                    manager.baseUrl())
                            : bundle.getString("AgentHubStartFailed"));
                });
            });
        }
    }

    private class ConfigureBotsAction extends AbstractAction {
        public ConfigureBotsAction() {
            super(bundle.getString("ConfigureBots"), SettingsAction.icons.small());
            putValue(LARGE_ICON_KEY, SettingsAction.icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.openBotManager(null);
        }
    }

    private class BotActivityAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/check-circle.png");
        public BotActivityAction() {
            super(bundle.getString("BotActivity"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            workspace.openBotActivity(0);
        }
    }

    private JMenu createBotPagesMenu() {
        ActionIcons icons = loadActionIcons(SmileStudio.class, "images/website.png");
        JMenu pagesMenu = new JMenu(bundle.getString("BotPages"));
        pagesMenu.setIcon(icons.small());
        populateBotPagesMenu(pagesMenu, HubClient.loadOfflinePages());
        pagesMenu.addMenuListener(new javax.swing.event.MenuListener() {
            @Override
            public void menuSelected(javax.swing.event.MenuEvent e) {
                populateBotPagesMenu(pagesMenu, HubClient.loadOfflinePages());
                Thread.ofPlatform().name("hub-pages-menu").daemon(true).start(() -> {
                    var pages = HubManager.getInstance().client().listAvailablePages();
                    SwingUtilities.invokeLater(() -> {
                        if (pagesMenu.isPopupMenuVisible()) {
                            populateBotPagesMenu(pagesMenu, pages);
                            pagesMenu.getPopupMenu().pack();
                        }
                    });
                });
            }

            @Override
            public void menuDeselected(javax.swing.event.MenuEvent e) {
            }

            @Override
            public void menuCanceled(javax.swing.event.MenuEvent e) {
            }
        });
        return pagesMenu;
    }

    private void populateBotPagesMenu(JMenu pagesMenu, java.util.List<HubClient.BotPageSummary> pages) {
        pagesMenu.removeAll();
        JMenuItem portalItem = new JMenuItem(bundle.getString("OpenBotPortal"));
        portalItem.addActionListener(e ->
                HubManager.getInstance().client().openPortalInBrowser(SmileStudio.this));
        pagesMenu.add(portalItem);
        if (!pages.isEmpty()) {
            pagesMenu.addSeparator();
        }
        for (HubClient.BotPageSummary page : pages) {
            JMenuItem item = new JMenuItem(page.title());
            item.addActionListener(e ->
                    HubManager.getInstance().client().openPageInBrowser(SmileStudio.this, page));
            pagesMenu.add(item);
        }
    }

    private class AgentHubHealthAction extends AbstractAction {
        public AgentHubHealthAction() {
            super(bundle.getString("InferenceHealth"), InferenceHealthAction.icons.small());
            putValue(LARGE_ICON_KEY, InferenceHealthAction.icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openAgentHubPage("/q/health");
        }
    }

    private class AgentHubMetricsAction extends AbstractAction {
        public AgentHubMetricsAction() {
            super(bundle.getString("InferenceMetrics"), InferenceMetricsAction.icons.small());
            putValue(LARGE_ICON_KEY, InferenceMetricsAction.icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openAgentHubPage("/q/metrics");
        }
    }

    private void openAgentHubPage(String path) {
        if (!HubManager.getInstance().isRunning()) {
            JOptionPane.showMessageDialog(this, bundle.getString("AgentHubNotRunning"),
                    bundle.getString("AgentHub"), JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        String base = HubManager.getInstance().baseUrl();
        try {
            if (base != null && Desktop.isDesktopSupported()) {
                Desktop.getDesktop().browse(URI.create(base + path));
            }
        } catch (Exception ex) {
            logger.error("Failed to open browser: {}", ex.getMessage());
        }
    }

    private class SettingsAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/settings.png");
        public SettingsAction() {
            super(bundle.getString("Settings"), icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openSettingsDialog(false);
        }
    }

    private void openSettingsDialog(boolean selectSsoTab) {
        SettingsDialog dialog = new SettingsDialog(
                SmileStudio.this,
                prefs,
                secrets,
                () -> licenseStore.load().isCommercialEntitled(),
                () -> openLicenseDialog(false));
        if (selectSsoTab) {
            dialog.selectEnterpriseSsoTab();
        }
        dialog.setVisible(true);
    }

    private void onOidcSessionStatus(OidcTokenManager.SessionStatusEvent event) {
        if (event != null && event.state() == OidcTokenManager.SessionState.REAUTH_REQUIRED) {
            promptSsoReauth(event.profileId());
        }
    }

    private void promptSsoReauth(String profileId) {
        String cleanProfile = (profileId == null || profileId.isBlank()) ? "default" : profileId.trim();
        if (shutdown.isShuttingDown() || !activeSsoReauthPrompts.add(cleanProfile)) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            if (shutdown.isShuttingDown() || !isDisplayable()) {
                activeSsoReauthPrompts.remove(cleanProfile);
                return;
            }
            ResourceBundle settingsBundle = ResourceBundle.getBundle(SettingsDialog.class.getName(), Locale.getDefault());
            JDialog prompt = new JDialog(SmileStudio.this, settingsBundle.getString("SsoReauthTitle"), false);
            prompt.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
            prompt.addWindowListener(new WindowAdapter() {
                @Override
                public void windowClosed(WindowEvent e) {
                    activeSsoReauthPrompts.remove(cleanProfile);
                }
            });
            JPanel body = new JPanel(new BorderLayout(10, 10));
            body.setBorder(BorderFactory.createEmptyBorder(14, 16, 12, 16));
            body.add(new JLabel(MessageFormat.format(settingsBundle.getString("SsoReauthBody"), cleanProfile)),
                    BorderLayout.CENTER);

            JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
            JButton signInBtn = new JButton(settingsBundle.getString("SsoReauthOpenSettings"));
            signInBtn.addActionListener(e -> {
                prompt.dispose();
                openSettingsDialog(true);
            });
            JButton dismissBtn = new JButton(settingsBundle.getString("SsoReauthDismiss"));
            dismissBtn.addActionListener(e -> prompt.dispose());
            buttons.add(signInBtn);
            buttons.add(dismissBtn);
            body.add(buttons, BorderLayout.SOUTH);

            prompt.setContentPane(body);
            prompt.pack();
            prompt.setLocationRelativeTo(SmileStudio.this);
            prompt.setVisible(true);
        });
    }

    private static class ExitAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/exit.png");
        public ExitAction() {
            super(bundle.getString("Exit") , icons.small());
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            for (Window window : Window.getWindows()) {
                if (window.isVisible() && window instanceof SmileStudio studio) {
                    // Simulates a user clicking the close button to trigger WindowListener.
                    studio.dispatchEvent(new WindowEvent(studio, WindowEvent.WINDOW_CLOSING));
                }
            }
        }
    }

    private class ShowFindDialogAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/search.png");
        ShowFindDialogAction() {
            super(bundle.getString("Find"), icons.small());
            int c = getToolkit().getMenuShortcutKeyMaskEx();
            putValue(ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_F, c));
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            if (replaceDialog.isVisible()) {
                replaceDialog.setVisible(false);
            }
            findDialog.setVisible(true);
        }
    }

    private class ShowReplaceDialogAction extends AbstractAction {
        static final ActionIcons icons = loadActionIcons(SmileStudio.class, "images/change.png");
        ShowReplaceDialogAction() {
            super(bundle.getString("Replace"), icons.small());
            int c = getToolkit().getMenuShortcutKeyMaskEx();
            putValue(ACCELERATOR_KEY, KeyStroke.getKeyStroke(KeyEvent.VK_H, c));
            putValue(LARGE_ICON_KEY, icons.large());
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            if (findDialog.isVisible()) {
                findDialog.setVisible(false);
            }
            replaceDialog.setVisible(true);
        }
    }

    private class TutorialAction extends AbstractAction {
        public TutorialAction() {
            super(bundle.getString("Tutorials"));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            browse(SmileStudio.this, "https://www.aihalo.dev//quickstart.html",
                    bundle.getString("Tutorials"));
        }
    }

    private class JavaDocAction extends AbstractAction {
        public JavaDocAction() {
            super(bundle.getString("JavaDocs"));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            browse(SmileStudio.this, "https://www.aihalo.dev//api/java/index.html",
                    bundle.getString("JavaDocs"));
        }
    }

    private class LicenseAction extends AbstractAction {
        public LicenseAction() {
            super(bundle.getString("License"));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            openLicenseDialog(false);
        }
    }

    private class AboutAction extends AbstractAction {
        public AboutAction() {
            super(bundle.getString("About"));
        }

        @Override
        public void actionPerformed(ActionEvent e) {
            String version = SmileStudio.class.getPackage().getImplementationVersion();
            if (version == null) version = "DEV";
            String statusSummary = formatAboutLicenseStatus(licenseState, LocalDate.now());
            String message = MessageFormat.format(
                    bundle.getString("AboutMessage"),
                    version,
                    statusSummary);
            JOptionPane.showMessageDialog(SmileStudio.this,
                    message,
                    bundle.getString("About"),
                    JOptionPane.INFORMATION_MESSAGE,
                    null);
        }
    }

    /**
     * Opens the given URL in the default system browser.  Falls back to a
     * plain {@link JOptionPane} message when the Desktop API is unavailable.
     *
     * @param parent  the parent component for any error dialog.
     * @param url     the URL to browse.
     * @param title   the dialog title used in the fallback message.
     */
    private static void browse(Component parent, String url, String title) {
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.BROWSE)) {
                    desktop.browse(new URI(url));
                    return;
                }
            }
        } catch (Exception ex) {
            logger.warn("Could not open browser for URL: {}", url, ex);
        }
        JOptionPane.showMessageDialog(parent,
                String.format("See %s at %s", title, url),
                title,
                JOptionPane.INFORMATION_MESSAGE);
    }

    /**
     * Returns a path for a new notebook that does not collide with any
     * existing file.  If {@code Untitled.jsh} already exists the method
     * appends a numeric suffix: {@code Untitled1.jsh}, {@code Untitled2.jsh}, …
     *
     * @return a non-existing path under the current workspace directory.
     */
    private Path uniqueUntitledPath() {
        Path base = workspace.cwd().resolve("Untitled.jsh");
        if (!Files.exists(base)) return base;
        for (int i = 1; i < Integer.MAX_VALUE; i++) {
            Path candidate = workspace.cwd().resolve("Untitled" + i + ".jsh");
            if (!Files.exists(candidate)) return candidate;
        }
        // Practically unreachable
        return base;
    }

    /**
     * Creates a new notebook.
     */
    private void newNotebook() {
        workspace.openNotebook(uniqueUntitledPath());
    }

    /**
     * Creates and shows the GUI. For thread safety, this method should be
     * invoked from the event dispatch thread.
     */
    public static void createAndShowGUI() {
        // Create and set up the window.
        SmileStudio studio = new SmileStudio();
        studio.setMinimumSize(new Dimension(800, 600));
        studio.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);

        // Route macOS Cmd+Q / Dock Quit through WINDOW_CLOSING so save prompts
        // and the two-phase exit sequence run instead of bypassing windowClosing.
        if (Desktop.isDesktopSupported()
                && Desktop.getDesktop().isSupported(Desktop.Action.APP_QUIT_STRATEGY)) {
            Desktop.getDesktop().setQuitStrategy(QuitStrategy.CLOSE_ALL_WINDOWS);
        }

        // macOS window settings
        if (SystemInfo.isMacFullWindowContentSupported) {
            // Full window content
            studio.getRootPane().putClientProperty("apple.awt.fullWindowContent", true);
            // Transparent title bar
            studio.getRootPane().putClientProperty("apple.awt.transparentTitleBar", true);
            // The window title is painted using the system appearance, and it overlaps
            // Swing components. Hide the window title.
            studio.getRootPane().putClientProperty("apple.awt.windowTitleVisible", false);
            // macOS red/orange/green buttons overlap Swing components (e.g. toolbar).
            // Add some space to avoid the overlapping.
            studio.toolBar.add(Box.createHorizontalStrut(70), 0);
        }

        // Set the frame at the center of screen
        studio.setLocationRelativeTo(null);
        // Display the window.
        studio.pack();
        studio.setVisible(true);
        // Maximize the frame. Must be after setVisible(true).
        studio.setExtendedState(JFrame.MAXIMIZED_BOTH);
        // Set a preferred size to maintain a consistent height of status bar.
        studio.statusBar.setPreferredSize(new Dimension(studio.getWidth(), 24));
    }

    /**
     * Starts Studio UI.
     * @param args command-line arguments.
     */
    public static void start(String[] args) {
        // macOS global settings
        // Must be set on main thread and before AWT/Swing is initialized
        if (SystemInfo.isMacOS) {
            // Disable Metal rendering pipeline to avoid CoreVideo CVDisplayLink crash
            // on display sleep/wake/reconfiguration (JDK-8357418, JBR-5145).
            // AWT falls back to the hardware-accelerated OpenGL pipeline.
            if (System.getProperty("sun.java2d.metal") == null) {
                System.setProperty("sun.java2d.metal", "false");
            }
            // To move the menu bar out of the main window to the top of the screen on macOS.
            System.setProperty("apple.laf.useScreenMenuBar", "true");
            // Appearance of window title bars: use current macOS appearance
            System.setProperty("apple.awt.application.appearance", "system");
            // Application name used in screen menu bar (in first menu after the "Apple" menu)
            System.setProperty("apple.awt.application.name", bundle.getString("AppName"));
        }

        if (SystemInfo.isWindows) {
            // Icons may become blurry due to desktop scaling with standard JDK.
            // Set to 1.0 for no scaling if running with standard JDK.
            // However, JBR optimizes HiDPI scaling.
            //System.setProperty("sun.java2d.uiScale", "1.0");
        }

        if (SystemInfo.isLinux) {
            // enable custom window decorations
            JFrame.setDefaultLookAndFeelDecorated(true);
            JDialog.setDefaultLookAndFeelDecorated(true);
        }

        if (GraphicsEnvironment.isHeadless()) {
            System.err.println("""
                    Cannot start Smile Studio as JVM is running in headless mode.
                    Run 'smile shell' for smile shell with Java.
                    Run 'smile scala' for smile shell with Scala.""");
            System.exit(1);
        }

        SessionLogs.pruneAsync();
        ioa.llm.SessionRetention.pruneWorkspaceAsync(Path.of(System.getProperty("user.dir")).resolve(".smile"));

        // Install font
        FlatJetBrainsMonoFont.install();
        // Application specific UI defaults
        FlatLaf.registerCustomDefaultsSource("smile.studio");
        // FlatLaf.setup() must be called in the main method, before creating
        // any Swing components or the Event Dispatch Thread (EDT).
        String theme = SmileStudio.prefs.get(SettingsDialog.UI_THEME_KEY, "Light");
        switch (theme) {
            case "Light", "IntelliJ" -> FlatIntelliJLaf.setup();
            case "Dark", "Darcula" -> FlatDarculaLaf.setup();
            default -> {
                logger.warn("Unknown theme '{}', falling back to Light", theme);
                FlatLightLaf.setup();
            }
        }

        // Creating and showing GUI in EDT.
        SwingUtilities.invokeLater(() -> {
            if (args != null && args.length > 0) {
                logger.warn("Smile Studio doesn't take arguments: {}", String.join(" ", args));
            }
            createAndShowGUI();
        });
    }
}
