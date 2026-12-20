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
package smile.studio.workspace;

import javax.swing.*;
import javax.swing.Timer;
import javax.swing.tree.TreePath;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.*;
import java.nio.file.*;
import java.text.MessageFormat;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntConsumer;
import com.formdev.flatlaf.util.SystemFileChooser;
import ioa.agent.Agent;
import ioa.agent.Coder;
import ioa.agent.bot.BotsConfig;
import smile.io.Paths;
import smile.io.Read;
import smile.shell.JShell;
import smile.studio.ProcessPanel;
import smile.studio.ServeManager;
import smile.studio.SmileStudio;
import smile.studio.bot.BotActivity;
import smile.studio.bot.BotManager;
import smile.studio.bot.HubAgentEndpoint;
import smile.studio.bot.HubManager;
import smile.studio.StudioConfig;
import smile.studio.agent.AgentPanel;
import smile.studio.notebook.Notebook;
import smile.studio.text.Notepad;
import smile.swing.FileExplorer;
import smile.swing.SmileUtilities;
import smile.swing.tree.DirectoryTreeNode;

/**
 * A notebook workspace.
 *
 * @author Haifeng Li
 */
public class Workspace extends JSplitPane {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(Workspace.class);
    private static final ResourceBundle bundle = ResourceBundle.getBundle(Workspace.class.getName(), Locale.getDefault());
    /**
     * Source code file name extensions.
     */
    private static final String[] SMILE_FILE_EXTENSIONS = {
            "jsh", // JShell scripts
            "sc",  // Scala scripts
            "kts", // Kotlin scripts
            "py", "ipynb"  // Python source files and Jupyter notebooks
    };
    /**
     * Tabular data file name extensions.
     */
    static final Set<String> DATA_FILE_EXTENSIONS = Set.of(
            "csv", "tsv", "arff", "parquet", "arrow", "feather", "avro", "sas", "sas7bdat", "jsonl"
    );
    /**
     * File size threshold (10 MB) above which opening a text file in Notepad
     * asks the user for confirmation.
     */
    static final long LARGE_TEXT_FILE_WARNING_BYTES = 10L * 1024 * 1024;
    /**
     * Hard file size limit (50 MB) above which a text file is refused by
     * Notepad to prevent exhausting JVM and system memory.
     */
    static final long MAX_TEXT_FILE_BYTES = 50L * 1024 * 1024;
    /**
     * File size threshold (100 MB) above which opening a tabular data file
     * asks the user whether to load all rows or a limited number of rows.
     */
    static final long LARGE_DATA_FILE_WARNING_BYTES = 100L * 1024 * 1024;
    /**
     * Default maximum number of rows to load when opening a large tabular data file.
     */
    static final int DEFAULT_DATA_ROW_LIMIT = 100_000;
    /**
     * Workspace FileChooser that points to its own recent directory.
     */
    private final SystemFileChooser fileChooser;
    /**
     * The project pane consists of explorer and notebook.
     */
    private final JSplitPane project = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
    /**
     * The tabbed pane for file/environment explorers.
     */
    private final JTabbedPane explorerTabs = new JTabbedPane();
    /**
     * The tabbed pane for notebooks, text editors, and workspace views (e.g. Agent Hub).
     */
    private final JTabbedPane editorTabs = new JTabbedPane();
    /**
     * The singleton Agent Hub activity tab, created on demand.
     */
    private BotActivity botActivity;
    /**
     * The singleton Bot routine manager tab, created on demand.
     */
    private BotManager botManager;
    /**
     * The tabbed pane for agent panels.
     */
    private final JTabbedPane agentTabs = new JTabbedPane();
    /**
     * Preferred order for agent tabs in Studio, aligned with the common user workflow:
     * Chief of Staff -> Product Manager -> Evangelist -> Sales -> Data Scientist ->
     * Architect -> Java Coder -> Python Coder -> UX Engineer -> Desktop Operator.
     */
    static final List<String> TAB_ORDER = List.of(
            "chief-of-staff", "product-manager", "evangelist", "sales",
            "data-scientist", "architect", "java-coder", "python-coder",
            "ux-engineer", "desktop-operator"
    );
    /**
     * Outstanding questions per agent panel, used to mark its tab until answered.
     */
    private final Map<AgentPanel, Integer> pendingQuestions = new IdentityHashMap<>();
    /**
     * The opened files, notebooks and plain text alike.
     */
    private final List<OpenFile> openFiles = new CopyOnWriteArrayList<>();
    /**
     * Index from absolute, normalized path string to the open {@link OpenFile},
     * enabling O(1) lookup in {@link #handleFileChanged} and {@link #openFile(Path)}.
     */
    private final Map<String, OpenFile> openFileIndex = new ConcurrentHashMap<>();
    /**
     * The file explorer of current working directory.
     */
    private final FileExplorer fileExplorer;
    /**
     * The explorer of runtime information.
     */
    private final KernelExplorer kernelExplorer;
    /**
     * The explorer of Bot personas and routines.
     */
    private final BotExplorer botExplorer;
    /**
     * The coding agents for each programming language, used for notebook code
     * completion. They are background instances, not the panel agents.
     */
    private final Map<String, Coder> coders = new HashMap<>();
    /**
     * The current working directory for the workspace.
     */
    private final Path cwd;
    /**
     * File-change watcher — single source of truth for the set of open files.
     */
    private final OpenFileWatcher fileWatcher = new OpenFileWatcher(List.of(), this::handleFileChanged);
    /**
     * Idle-triggered auto saver. {@code fileWatcher} is assigned above, so its
     * supplier is safe to capture here.
     */
    private final AutoSaver autoSaver = new AutoSaver(this::openFiles, this::autoSave);

    /**
     * Constructor.
     *
     * @param cwd the current working directory for the workspace.
     */
    public Workspace(Path cwd) {
        super(JSplitPane.HORIZONTAL_SPLIT);
        this.cwd = cwd;
        this.fileChooser = new SystemFileChooser();
        fileChooser.setCurrentDirectory(cwd.toFile());

        fileExplorer = new FileExplorer(cwd);
        kernelExplorer = new KernelExplorer(cwd, fileChooser);
        botExplorer = new BotExplorer();
        explorerTabs.addTab(bundle.getString("ProjectTab"), new JScrollPane(fileExplorer));
        explorerTabs.addTab(bundle.getString("KernelTab"), kernelExplorer);
        explorerTabs.addTab(bundle.getString("BotsTab"), botExplorer);

        // Record this project in ${smile.home}/conf/projects.json for cross-project
        // Bot routines (/daily-log and /daily-recap) and sync to Agent Hub if running.
        Thread.ofPlatform().name("projects-config-sync").daemon(true).start(() -> {
            try {
                ioa.agent.bot.ProjectsConfig.registerProject(cwd);
                HubManager.getInstance().syncTrackedProjects();
            } catch (Exception ex) {
                logger.debug("Could not record project in projects.json: {}", ex.getMessage());
            }
        });

        for (var file : getOpenFilePaths()) {
            try {
                openFile(file, false);
            } catch (Exception ex) {
                logger.error("Failed to restore open file {}: {}", file, ex.getMessage());
            }
        }

        // Open default files (Welcome and Release Notes) if there are no previously opened files.
        if (fileWatcher.files().isEmpty()) {
            Path welcome = resolveHomeFile("Welcome");
            Path releaseNotes = resolveHomeFile("Release Notes");

            if (Files.isRegularFile(welcome)) {
                openFile(welcome, false);
            }
            if (Files.isRegularFile(releaseNotes)) {
                openFile(releaseNotes, false);
            }
        }

        // Register service panel listeners before opening Bot Activities so any
        // immediate Agent Hub start/attach notification docks the Agent Hub tab.
        registerServicePanelListeners();

        // Always open Bot Activities on startup and keep it focused as the primary operational tab.
        openBotActivity(0);

        // Separate Coder instances for notebook code completion. They are not
        // registered in the agent directory and never appear as tabs: the panel
        // agents below answer @james/@guido, and these only serve complete/generate.
        coders.put("Java", initCoder("java-coder", cwd));
        coders.put("Python", initCoder("python-coder", cwd));

        // The panel is loaded from the agent catalog, not a hardcoded list, so a
        // new agent under ioa/agent or $smile.home/agents appears with no change
        // here. The catalog fails fast on a call-out name collision.
        // Tabs are ordered according to the canonical user workflow.
        List<Agent> panel = new ArrayList<>();
        try {
            var entries = new ArrayList<>(ioa.agent.AgentCatalog.load(cwd));
            entries.sort((a, b) -> {
                int ia = TAB_ORDER.indexOf(a.name());
                int ib = TAB_ORDER.indexOf(b.name());
                if (ia >= 0 && ib >= 0) return Integer.compare(ia, ib);
                if (ia >= 0) return -1;
                if (ib >= 0) return 1;
                return a.name().compareTo(b.name());
            });
            for (var entry : entries) {
                Agent agent = initAgent(entry.spec(), cwd);
                if (agent != null) {
                    panel.add(agent);
                    openAgent(agent, agentPanel(agent));
                }
            }
            HubAgentEndpoint.registerAll(
                    ioa.agent.LocalAgentDirectory.shared(),
                    entries.stream().map(ioa.agent.AgentCatalog.Entry::spec).toList(),
                    HubManager.getInstance()::client,
                    StudioConfig.instances(),
                    HubManager.getInstance()::trackSubmittedRun
            );
        } catch (Exception ex) {
            logger.error("Failed to load the agent catalog: {}", ex.getMessage());
        }

        // Make installed plugins' skills invocable on every top-level agent. The
        // skills are already translated to ioa's shape; adding them to each agent's
        // conversation is all that is needed for /<skill> to run (ADR-004).
        addPluginSkills(panel.toArray(Agent[]::new));

        project.setLeftComponent(explorerTabs);
        project.setRightComponent(editorTabs);
        project.setResizeWeight(0.2);

        setFileExplorerMouseListener();
        setEditorTabsListener();
        setEditorTabCloseCallback();
        setLeftComponent(project);
        setRightComponent(agentTabs);
        setResizeWeight(0.55);
    }

    /**
     * Opens a file when double-clicking it in the explorer.
     */
    private void setFileExplorerMouseListener() {
        fileExplorer.addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                // Check if the event is a double click
                if (e.getClickCount() == 2) {
                    // Determine which row/path was clicked at the coordinates
                    int selRow = fileExplorer.getRowForLocation(e.getX(), e.getY());
                    TreePath selPath = fileExplorer.getPathForLocation(e.getX(), e.getY());

                    if (selRow != -1 && selPath != null) {
                        if (selPath.getLastPathComponent() instanceof DirectoryTreeNode node) {
                            Path path = node.path();
                            if (Files.isRegularFile(path)) {
                                openFile(path);
                            }
                        }
                    }
                }
            }
        });
    }

    /**
     * Initializes a top-level agent from its loaded spec. The call-out name and
     * tab title come from the spec's {@code callName} and {@code title}
     * frontmatter, so a new agent needs no Studio-side wiring beyond a spec.
     *
     * @param spec the agent specification.
     * @param cwd the working directory for the agent.
     * @return the agent, or null when it failed to initialize.
     */
    private Agent initAgent(Agent.Spec spec, Path cwd) {
        try {
            Agent agent = new Agent(spec, SmileStudio::llm, cwd);
            applyDefaultModel(agent);
            return agent;
        } catch (Exception ex) {
            logger.error("Failed to initialize agent {}: {}", spec.name(), ex.getMessage());
        }
        return null;
    }

    /**
     * Initializes a background coder for notebook code completion. It is not
     * registered in the agent directory: the panel agent with the same spec is
     * the one peers address, and a second registration would replace it.
     *
     * @param name the agent spec name, e.g. {@code java-coder}.
     * @param cwd the working directory for the coder.
     * @return the coder, or null when its spec failed to load.
     */
    private Coder initCoder(String name, Path cwd) {
        try {
            Coder coder = new Coder(name, SmileStudio::llm, cwd, false);
            applyDefaultModel(coder);
            return coder;
        } catch (Exception ex) {
            logger.error("Failed to initialize coder {}: {}", name, ex.getMessage());
        }
        return null;
    }

    private static void applyDefaultModel(Agent agent) {        if (agent == null) {
            return;
        }
        var def = SmileStudio.llmServices().defaultModel();
        if (def != null) {
            String existing = agent.conversation().params().getProperty(ioa.llm.client.LLM.MODEL, "");
            if (existing == null || existing.isBlank()) {
                agent.conversation().params().setProperty(ioa.llm.client.LLM.MODEL, def.model().id());
            }
        }
    }

    /**
     * Adds every installed plugin's skills to each top-level agent, so a plugin's
     * skills and translated commands are invocable as slash commands. A no-op when
     * plugins were never bootstrapped (headless use).
     *
     * @param agents the agents to attach the skills to; null entries are skipped.
     */
    private static void addPluginSkills(Agent... agents) {
        var loader = smile.studio.plugin.PluginLoader.shared();
        if (loader == null) {
            return;
        }
        var skills = loader.pluginSkills();
        if (skills.isEmpty()) {
            return;
        }
        for (Agent agent : agents) {
            if (agent != null) {
                agent.conversation().addSkills(skills);
            }
        }
    }

    /**
     * Refreshes model selectors on every agent panel after settings change.
     */
    public void refreshAgentModelSelectors() {
        for (int i = 0; i < agentTabs.getTabCount(); i++) {
            Component c = agentTabs.getComponentAt(i);
            if (c instanceof AgentPanel panel) {
                panel.refreshModels();
            }
        }
    }

    /**
     * Registers a top-level agent under its spec's call-out name and shows its
     * tab, titled with the spec's display title. The session already carries the
     * call-out name from the spec, so this only registers it in the directory.
     * A queued request selects that tab so the turn's progress is visible. A
     * question selects it too and marks the tab, so an agent that blocks on user
     * input is brought to front even when the user has switched to another
     * agent's tab, and stays marked until answered.
     */
    private void openAgent(Agent agent, AgentPanel panel) {
        if (agent == null) {
            return;
        }
        String title = agent.spec().title();
        ioa.agent.LocalAgentDirectory.shared().register(agent.session());
        agent.session().addListener(new ioa.agent.AgentListener() {
            @Override
            public void onQueued(ioa.agent.AgentRequest request) {
                SwingUtilities.invokeLater(() -> agentTabs.setSelectedComponent(panel));
            }

            @Override
            public void onQuestion(String runId, ioa.llm.tool.Question question) {
                SwingUtilities.invokeLater(() -> {
                    markQuestionPending(title, panel, question);
                    agentTabs.setSelectedComponent(panel);
                });
            }
        });
        agentTabs.addTab(title, panel);
    }

    /**
     * Marks an agent's tab while it waits on a question, and registers a
     * completion callback that clears the mark when the question is answered or
     * cancelled. The callback fires on the thread that completes the answer, so
     * it re-enters the event dispatch thread before touching Swing.
     *
     * @param title the tab's base title.
     * @param panel the agent's panel, i.e. the tab component.
     * @param question the question the agent is waiting on.
     */
    private void markQuestionPending(String title, AgentPanel panel, ioa.llm.tool.Question question) {
        pendingQuestions.merge(panel, 1, Integer::sum);
        int index = indexOfAgent(panel);
        if (index >= 0) {
            agentTabs.setTitleAt(index, title + "  \u2753");
        }
        question.ask().whenComplete((answer, error) ->
                SwingUtilities.invokeLater(() -> clearQuestionPending(title, panel)));
    }

    /**
     * Clears one pending question from an agent's tab, restoring the base title
     * once no question remains outstanding for that agent.
     *
     * @param title the tab's base title.
     * @param panel the agent's panel, i.e. the tab component.
     */
    private void clearQuestionPending(String title, AgentPanel panel) {
        int remaining = pendingQuestions.merge(panel, -1, Integer::sum);
        if (remaining <= 0) {
            pendingQuestions.remove(panel);
            int index = indexOfAgent(panel);
            if (index >= 0) {
                agentTabs.setTitleAt(index, title);
            }
        }
    }

    /**
     * Returns the index of an agent's tab, or -1 if it is no longer installed.
     *
     * @param panel the agent's panel, i.e. the tab component.
     * @return the tab index, or -1 when the tab is absent.
     */
    private int indexOfAgent(AgentPanel panel) {
        return agentTabs.indexOfComponent(panel);
    }

    /**
     * Converts an agent spec name (e.g. {@code chief-of-staff}) to its resource bundle
     * key prefix (e.g. {@code ChiefOfStaff}).
     */
    static String agentKeyPrefix(String name) {
        if ("pythonista".equalsIgnoreCase(name)) {
            return "PythonCoder";
        }
        StringBuilder sb = new StringBuilder();
        for (String word : name.split("[_-]+")) {
            if (!word.isEmpty()) {
                sb.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return sb.toString();
    }

    /**
     * Creates an agent panel with its welcome banner. If the resource bundle contains
     * customized welcome and output messages for the agent, they are used; otherwise,
     * the banner falls back to a generic greeting using the agent's title and description
     * from its specification.
     *
     * @param agent the agent to open.
     * @return the agent's panel.
     */
    private AgentPanel agentPanel(Agent agent) {
        var panel = new AgentPanel(agent, this);
        var spec = agent.spec();
        String prefix = agentKeyPrefix(spec.name());
        String welcomeKey = prefix + "Welcome";
        String outputKey = prefix + "Output";

        String welcome = bundle.containsKey(welcomeKey)
                ? bundle.getString(welcomeKey)
                : MessageFormat.format(bundle.getString("AgentWelcome"), spec.title());

        String output = bundle.containsKey(outputKey)
                ? bundle.getString(outputKey)
                : spec.description();

        panel.welcome(JShell.logo.replaceAll("(?m)^\\s{3}", "") +
                        bundle.getString("WelcomeSeparator") + '\n' +
                        welcome + "\n\n" +
                        bundle.getString("Tips"),
                MessageFormat.format(bundle.getString("WelcomeOutput"), System.getProperty("user.dir")) +
                        "\n\n" + output);
        return panel;
    }

    /**
     * Sets the callback for closing editor tabs.
     */
    private void setEditorTabCloseCallback() {
        editorTabs.putClientProperty("JTabbedPane.tabClosable", true);
        editorTabs.putClientProperty("JTabbedPane.tabCloseCallback",
                (IntConsumer) tabIndex -> {
                    Component comp = editorTabs.getComponentAt(tabIndex);
                    if (comp instanceof OpenFile openFile) {
                        if (closeFile(openFile)) {
                            editorTabs.removeTabAt(tabIndex);
                            // openFiles and fileWatcher are already updated inside closeFile().
                        }
                    } else if (comp == ServeManager.getInstance().panel()) {
                        editorTabs.removeTabAt(tabIndex);
                        Thread.ofPlatform().name("serve-tab-stop").daemon(true).start(() -> {
                            ServeManager.getInstance().stop();
                            kernelExplorer.refreshLoadedModelIdsAsync();
                        });
                    } else if (comp == HubManager.getInstance().panel()) {
                        editorTabs.removeTabAt(tabIndex);
                        Thread.ofPlatform().name("hub-tab-stop").daemon(true).start(() -> {
                            HubManager.getInstance().stop();
                            SwingUtilities.invokeLater(this::onBotManagerSaved);
                        });
                    } else {
                        editorTabs.removeTabAt(tabIndex);
                    }
                });
    }

    /**
     * Registers start and stop listeners on {@link ServeManager} and {@link HubManager}
     * so their {@link ProcessPanel}s automatically dock into and close from {@link #editorTabs}.
     */
    private void registerServicePanelListeners() {
        ServeManager.getInstance().addStartListener(event -> openServicePanel(
                bundle.getString("InferenceServiceTab"), event.panel(), !event.background()));
        ServeManager.getInstance().addStopListener(this::closeServicePanel);
        HubManager.getInstance().addStartListener(panel ->
                openServicePanel(bundle.getString("AgentHubTab"), panel));
        HubManager.getInstance().addStopListener(this::closeServicePanel);
    }

    /**
     * Opens a service {@link ProcessPanel} tab in {@link #editorTabs}, keeping
     * {@code Bot Activities} focused if it is currently the active tab.
     *
     * @param title the tab title (e.g. {@code "Serve Engine"} or {@code "Agent Hub"}).
     * @param panel the process output panel.
     */
    public void openServicePanel(String title, ProcessPanel panel) {
        openServicePanel(title, panel, true);
    }

    /**
     * Opens a service {@link ProcessPanel} tab in {@link #editorTabs}.
     *
     * @param title  the tab title (e.g. {@code "Serve Engine"} or {@code "Agent Hub"}).
     * @param panel  the process output panel.
     * @param select whether to make the tab the selected tab. A background attach
     *               passes {@code false} so an engine appearing elsewhere does not
     *               pull focus out of the editor.
     */
    public void openServicePanel(String title, ProcessPanel panel, boolean select) {
        if (panel == null) {
            return;
        }
        boolean keepBotActivityFocused = editorTabs.getSelectedComponent() == botActivity;
        int index = editorTabs.indexOfComponent(panel);
        if (index == -1) {
            editorTabs.addTab(title, panel);
        }
        if (select && !keepBotActivityFocused) {
            editorTabs.setSelectedComponent(panel);
        }
    }

    /**
     * Opens (and optionally focuses) the {@code Agent Hub} service tab in {@link #editorTabs}.
     *
     * @param select whether to make the {@code Agent Hub} tab the selected tab.
     */
    public void openAgentHubTab(boolean select) {
        ProcessPanel panel = HubManager.getInstance().panel();
        if (panel == null) {
            return;
        }
        boolean keepBotActivityFocused = !select && editorTabs.getSelectedComponent() == botActivity;
        int index = editorTabs.indexOfComponent(panel);
        if (index == -1) {
            editorTabs.addTab(bundle.getString("AgentHubTab"), panel);
        }
        if (select || !keepBotActivityFocused) {
            editorTabs.setSelectedComponent(panel);
        }
    }

    /**
     * Removes a service {@link ProcessPanel} tab from {@link #editorTabs} if present.
     *
     * @param panel the process output panel to remove.
     */
    public void closeServicePanel(ProcessPanel panel) {
        if (panel == null) {
            return;
        }
        int index = editorTabs.indexOfComponent(panel);
        if (index >= 0) {
            editorTabs.removeTabAt(index);
        }
    }

    /**
     * Sets the listener for switching editor tabs to refresh the kernel explorer
     * or focus the Bot explorer when Bot Routines is selected.
     */
    private void setEditorTabsListener() {
        editorTabs.addChangeListener(e -> {
            if (editorTabs.getSelectedComponent() instanceof Notebook notebook) {
                kernelExplorer.refresh(notebook.kernel());
            } else if (editorTabs.getSelectedComponent() == botManager && botManager != null) {
                botManager.refreshRulesAndProjectsFromHub();
                explorerTabs.setSelectedComponent(botExplorer);
                botExplorer.selectRoutine(botManager.selectedRoutineId());
            }
        });
    }

    /**
     * Opens or focuses the Agent Hub activity tab on the requested sub-tab.
     *
     * @param initialTab the sub-tab index (`0` = Approvals, `1` = Runs).
     */
    public void openBotActivity(int initialTab) {
        if (botActivity == null) {
            botActivity = new BotActivity(initialTab);
        } else {
            botActivity.selectTab(initialTab);
            botActivity.refreshAllAsync();
        }
        int index = editorTabs.indexOfComponent(botActivity);
        if (index == -1) {
            editorTabs.addTab(bundle.getString("BotActivitiesTab"), botActivity);
        }
        editorTabs.setSelectedComponent(botActivity);
    }

    /**
     * Opens or focuses the Bot Routine Manager tab, optionally selecting the given routine.
     *
     * @param routineId optional routine ID to select.
     */
    public void openBotManager(String routineId) {
        if (botManager == null) {
            botManager = new BotManager(routineId, this::onBotManagerSaved);
        } else {
            botManager.selectRoutine(routineId);
        }
        int index = editorTabs.indexOfComponent(botManager);
        if (index == -1) {
            editorTabs.addTab(bundle.getString("BotRoutinesTab"), botManager);
        }
        editorTabs.setSelectedComponent(botManager);
        explorerTabs.setSelectedComponent(botExplorer);
        botExplorer.selectRoutine(botManager.selectedRoutineId());
    }

    /**
     * Opens or focuses the Bot Routine Manager tab prepared for creating a new routine.
     *
     * @param bot optional Bot persona to pre-populate in the form.
     */
    public void openNewBotRoutine(BotsConfig.BotSpec bot) {
        if (botManager == null) {
            botManager = new BotManager(null, this::onBotManagerSaved);
        }
        botManager.prepareNewRoutine(bot);
        int index = editorTabs.indexOfComponent(botManager);
        if (index == -1) {
            editorTabs.addTab(bundle.getString("BotRoutinesTab"), botManager);
        }
        editorTabs.setSelectedComponent(botManager);
        explorerTabs.setSelectedComponent(botExplorer);
    }

    /**
     * Refreshes the Bot Explorer, Bot Routine Manager, and Bot Activities panels after a config change.
     */
    public void notifyBotsSaved() {
        onBotManagerSaved();
        if (botManager != null) {
            botManager.selectRoutine(null);
            botExplorer.selectRoutine(botManager.selectedRoutineId());
        }
    }

    private void onBotManagerSaved() {
        botExplorer.refresh();
        if (botManager != null) {
            botExplorer.selectRoutine(botManager.selectedRoutineId());
        }
        if (botActivity != null) {
            botActivity.refreshAllAsync();
        }
    }

    /**
     * Saves the list of opened file paths to a local properties file.
     */
    public void saveOpenFilePaths() {
        Path path = cwd.resolve(".smile", "studio.properties");
        Properties properties = new Properties();

        // Store each file path with a unique key (e.g., file.1, file.2, ...)
        // fileWatcher.files() preserves insertion order via the LinkedHashSet.
        List<String> openFiles = fileWatcher.files();
        for (int i = 0; i < openFiles.size(); i++) {
            properties.setProperty("file." + (i + 1), openFiles.get(i));
        }

        try {
            Files.createDirectories(path.getParent());
            try (OutputStream output = Files.newOutputStream(path)) {
                properties.store(output, "Smile Studio Properties");
            }
        } catch (IOException e) {
            logger.error("Error saving studio properties file: {}", e.getMessage());
        }
    }

    /**
     * Gets the list of opened file paths in previous session from a local properties file,
     * skipping entries that are invalid, deleted, moved, or not regular files.
     */
    public List<Path> getOpenFilePaths() {
        return readOpenFilePaths(cwd.resolve(".smile", "studio.properties"));
    }

    /**
     * Reads previously opened file paths from a properties file, skipping
     * malformed, missing, or non-regular entries.
     *
     * @param path the path to {@code studio.properties}.
     * @return the list of existing regular file paths to restore.
     */
    static List<Path> readOpenFilePaths(Path path) {
        List<Path> files = new ArrayList<>();
        if (Files.exists(path)) {
            Properties properties = new Properties();
            try (InputStream input = Files.newInputStream(path)) {
                properties.load(input);
                for (int i = 1; i <= 100; i++) {
                    String file = properties.getProperty("file." + i);
                    if (file == null) {
                        break;
                    }
                    if (file.isBlank()) {
                        continue;
                    }
                    try {
                        Path filePath = Path.of(file);
                        if (Files.isRegularFile(filePath)) {
                            files.add(filePath);
                        } else {
                            logger.warn("Skipping missing or non-regular file from studio.properties: {}", file);
                        }
                    } catch (InvalidPathException ex) {
                        logger.warn("Skipping invalid file path from studio.properties '{}': {}", file, ex.getMessage());
                    }
                }
            } catch (IOException ex) {
                logger.error("Error reading studio properties file: {}", ex.getMessage());
            }
        }

        return files;
    }

    /**
     * Resolves a file from the SMILE home directory, with fallback to universal resources
     * for development and testing environments.
     *
     * @param name the file name (e.g., "Welcome", "Release Notes").
     * @return the resolved path, or the default smile.home path if not found.
     */
    public static Path resolveHomeFile(String name) {
        String homeProp = System.getProperty("smile.home");
        Path home = homeProp != null ? Path.of(homeProp) : Path.of(".");
        Path file = home.resolve(name);
        if (Files.exists(file)) return file;
        Path md = home.resolve(name + ".md");
        if (Files.exists(md)) return md;
        Path universal = home.resolve("studio/src/universal").resolve(name);
        if (Files.exists(universal)) return universal;
        Path universalMd = home.resolve("studio/src/universal").resolve(name + ".md");
        if (Files.exists(universalMd)) return universalMd;
        Path rootUniversal = Path.of("studio/src/universal", name);
        if (Files.exists(rootUniversal)) return rootUniversal;
        Path rootUniversalMd = Path.of("studio/src/universal", name + ".md");
        if (Files.exists(rootUniversalMd)) return rootUniversalMd;
        return file;
    }

    /**
     * Returns the opened files, notebooks and plain text alike.
     *
     * @return the opened files.
     */
    public List<OpenFile> openFiles() {
        return openFiles;
    }

    /**
     * Returns the workspace's auto saver, which the application toggles from the
     * Auto Save menu item.
     *
     * @return the auto saver.
     */
    public AutoSaver autoSaver() {
        return autoSaver;
    }

    /**
     * Persists one file without a Save-As prompt, suppressing the failed-save
     * dialog that the interactive {@link #saveFile(OpenFile, boolean)} shows.
     * Failures are logged because the auto save runs unattended.
     *
     * @param openFile the file to save.
     */
    private void autoSave(OpenFile openFile) {
        try {
            openFile.save();
            fileWatcher.recordModTime(openFile.getFile().toAbsolutePath().normalize());
        } catch (IOException ex) {
            logger.warn("Auto save failed for {}: {}", openFile.getFile(), ex.getMessage());
        }
    }

    /**
     * Returns the opened notebooks.
     *
     * @return the opened notebooks.
     */
    public List<Notebook> notebooks() {
        return openFiles.stream()
                .filter(Notebook.class::isInstance)
                .map(Notebook.class::cast)
                .toList();
    }

    /**
     * Returns the selected file.
     *
     * @return the selected file.
     */
    public Optional<OpenFile> selectedFile() {
        if (editorTabs.getSelectedComponent() instanceof OpenFile openFile) {
            return Optional.of(openFile);
        } else {
            return Optional.empty();
        }
    }

    /**
     * Returns the selected notebook.
     *
     * @return the selected notebook.
     */
    public Optional<Notebook> notebook() {
        if (editorTabs.getSelectedComponent() instanceof Notebook notebook) {
            return Optional.of(notebook);
        } else {
            return Optional.empty();
        }
    }

    /**
     * Returns true if the file has a tabular data file extension that should
     * be opened in a table view.
     *
     * @param path the file path.
     * @return true if the file is a supported tabular data file.
     */
    public static boolean isDataFile(Path path) {
        return DATA_FILE_EXTENSIONS.contains(Paths.getFileExtension(path));
    }

    /**
     * Formats a byte count in megabytes with one decimal place.
     *
     * @param bytes the size in bytes.
     * @return the formatted size in MB.
     */
    static String formatSizeMB(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /**
     * Checks whether a text file is small enough to open safely in Notepad.
     * Shows a warning dialog if the file exceeds {@link #MAX_TEXT_FILE_BYTES},
     * or a confirmation dialog if it exceeds {@link #LARGE_TEXT_FILE_WARNING_BYTES}.
     *
     * @param path the file path.
     * @return true if the file should be opened in Notepad, false otherwise.
     * @throws IOException if the file size cannot be read.
     */
    private boolean confirmOpenTextFile(Path path) throws IOException {
        long size = Files.size(path);
        String filename = path.getFileName().toString();
        if (size > MAX_TEXT_FILE_BYTES) {
            JOptionPane.showMessageDialog(
                    this,
                    MessageFormat.format(
                            bundle.getString("FileTooLargeMessage"),
                            filename,
                            formatSizeMB(size),
                            formatSizeMB(MAX_TEXT_FILE_BYTES)),
                    bundle.getString("FileTooLargeTitle"),
                    JOptionPane.WARNING_MESSAGE);
            return false;
        }
        if (size > LARGE_TEXT_FILE_WARNING_BYTES) {
            int choice = JOptionPane.showConfirmDialog(
                    this,
                    MessageFormat.format(
                            bundle.getString("LargeFileWarningMessage"),
                            filename,
                            formatSizeMB(size)),
                    bundle.getString("LargeFileWarningTitle"),
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            return choice == JOptionPane.YES_OPTION;
        }
        return true;
    }

    /**
     * Prompts the user for the row limit when opening a large tabular data file.
     * If the file is at or below {@link #LARGE_DATA_FILE_WARNING_BYTES}, returns
     * {@link Integer#MAX_VALUE} without showing a dialog.
     *
     * @param path the file path.
     * @return the maximum number of rows to load, or {@link OptionalInt#empty()}
     *         if the user cancels.
     * @throws IOException if the file size cannot be read.
     */
    private OptionalInt promptDataFileRowLimit(Path path) throws IOException {
        long size = Files.size(path);
        if (size <= LARGE_DATA_FILE_WARNING_BYTES) {
            return OptionalInt.of(Integer.MAX_VALUE);
        }

        String filename = path.getFileName().toString();
        JLabel messageLabel = new JLabel(MessageFormat.format(
                bundle.getString("LargeDataFileWarningMessage"),
                filename,
                formatSizeMB(size)));

        JRadioButton limitRadio = new JRadioButton(bundle.getString("LoadRowLimitOption"), true);
        JRadioButton allRadio = new JRadioButton(bundle.getString("LoadAllRowsOption"), false);
        ButtonGroup group = new ButtonGroup();
        group.add(limitRadio);
        group.add(allRadio);

        JSpinner limitSpinner = new JSpinner(
                new SpinnerNumberModel(DEFAULT_DATA_ROW_LIMIT, 1, Integer.MAX_VALUE, 10_000));
        limitRadio.addActionListener(e -> limitSpinner.setEnabled(true));
        allRadio.addActionListener(e -> limitSpinner.setEnabled(false));

        JPanel limitPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        limitPanel.add(limitRadio);
        limitPanel.add(limitSpinner);

        JPanel allPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        allPanel.add(allRadio);

        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        messageLabel.setAlignmentX(Component.LEFT_ALIGNMENT);
        limitPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        allPanel.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(messageLabel);
        panel.add(Box.createVerticalStrut(8));
        panel.add(limitPanel);
        panel.add(allPanel);

        int choice = JOptionPane.showConfirmDialog(
                this,
                panel,
                bundle.getString("LargeDataFileWarningTitle"),
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.WARNING_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return OptionalInt.empty();
        }
        if (allRadio.isSelected()) {
            return OptionalInt.of(Integer.MAX_VALUE);
        }
        try {
            limitSpinner.commitEdit();
        } catch (java.text.ParseException ex) {
            // Keep last valid spinner value
        }
        return OptionalInt.of(((Number) limitSpinner.getValue()).intValue());
    }

    /**
     * Opens a file as a tab or data table. Notebooks are opened as notebooks;
     * tabular data files are opened in a table view backed by a DataFrame;
     * other non-binary files are opened in a plain text editor; binary files
     * are handed over to the desktop.
     *
     * @param path the file path.
     */
    public void openFile(Path path) {
        openFile(path, true);
    }

    /**
     * Opens a file, optionally suppressing modal dialogs and external desktop
     * launches when restoring files non-interactively at startup.
     *
     * @param path        the file path.
     * @param interactive {@code true} for user-initiated opens that may display
     *                    confirmation or error dialogs; {@code false} for
     *                    non-interactive startup restoration.
     */
    void openFile(Path path, boolean interactive) {
        path = path.toAbsolutePath().normalize();
        Path fileNamePath = path.getFileName();
        String filename = fileNamePath != null ? fileNamePath.toString() : path.toString();

        if (!interactive && !Files.isRegularFile(path)) {
            logger.warn("Skipping missing or non-regular file: {}", path);
            return;
        }

        // already opened — just switch to its tab
        if (fileWatcher.isOpen(path)) {
            OpenFile openFile = openFileIndex.get(path.toString());
            if (openFile == null) {
                logger.warn("Tab {} not found", filename);
                return;
            }
            int index = editorTabs.indexOfComponent((Component) openFile);
            if (index != -1) {
                editorTabs.setSelectedIndex(index);
            } else {
                logger.warn("Tab {} not found", filename);
            }
            return;
        }

        OpenFile openFile;
        try {
            String ext = Paths.getFileExtension(path);
            if (Arrays.asList(SMILE_FILE_EXTENSIONS).contains(ext)) {
                openFile = new Notebook(path, coders, kernelExplorer::refresh);
            } else if (isDataFile(path)) {
                if (!interactive) {
                    logger.warn("Skipping data file during startup restore: {}", path);
                    return;
                }
                OptionalInt limit = promptDataFileRowLimit(path);
                if (limit.isEmpty()) {
                    return;
                }
                var df = Read.data(path, limit.getAsInt());
                SmileUtilities.show(df, filename + " [" + df.nrow() + " × " + df.ncol() + "]");
                return;
            } else if (!Paths.isBinary(path)) {
                if (interactive) {
                    if (!confirmOpenTextFile(path)) {
                        return;
                    }
                } else {
                    long size = Files.size(path);
                    if (size > LARGE_TEXT_FILE_WARNING_BYTES) {
                        logger.warn("Skipping large text file during startup restore ({}): {}",
                                formatSizeMB(size), path);
                        return;
                    }
                }
                openFile = new Notepad(path);
            } else {
                if (!interactive) {
                    logger.warn("Skipping binary file during startup restore: {}", path);
                    return;
                }
                var desktop = Desktop.getDesktop();
                if (desktop.isSupported(Desktop.Action.OPEN)) {
                    try {
                        desktop.open(path.toFile());
                    } catch (IOException ex) {
                        JOptionPane.showMessageDialog(this,
                                "Failed to open: " + ex.getMessage(),
                                "Error", JOptionPane.ERROR_MESSAGE);
                    }
                }
                return;
            }
        } catch (Exception ex) {
            logger.error("Failed to open file {}: {}", path, ex.getMessage());
            if (interactive) {
                JOptionPane.showMessageDialog(this,
                        "Failed to open " + filename + ": " + ex.getMessage(),
                        "Error", JOptionPane.ERROR_MESSAGE);
            }
            return;
        }

        // Route edits to the auto saver so it can schedule a debounced save.
        openFile.setChangeListener(autoSaver::documentChanged);

        editorTabs.addTab(filename, (Component) openFile);
        editorTabs.setSelectedComponent((Component) openFile);
        openFiles.add(openFile);
        openFileIndex.put(path.toString(), openFile);
        fileWatcher.addFile(path);
        fileWatcher.recordModTime(path);
        fileWatcher.watchDirectory(path.getParent());
    }

    /**
     * Opens a notebook.
     *
     * @param path the notebook file path.
     */
    public void openNotebook(Path path) {
        openFile(path);
    }

    /**
     * Opens a file with file chooser.
     */
    public void openFile() {
        fileChooser.setDialogTitle(bundle.getString("OpenNotebook"));
        fileChooser.setFileFilter(new SystemFileChooser.FileNameExtensionFilter(
                bundle.getString("SmileFile"), SMILE_FILE_EXTENSIONS));
        if (fileChooser.showOpenDialog(this) == SystemFileChooser.APPROVE_OPTION) {
            Path file = fileChooser.getSelectedFile().toPath();
            openFile(file);
        }
    }

    /**
     * Prompts to save every unsaved open file without closing tabs or kernels.
     * Call this on the Swing EDT during Phase 1 of application exit so that
     * cancelling on any file leaves the entire workspace intact.
     *
     * @return {@code true} if every file was saved or explicitly discarded;
     *         {@code false} if the user cancelled.
     */
    public boolean confirmAndSaveAll() {
        for (OpenFile openFile : List.copyOf(openFiles)) {
            if (!confirmAndSave(openFile)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Closes a file with prompt to save if there are unsaved changes.
     *
     * @param openFile the file to close.
     * @return true if the file is closed, false if the close operation is canceled.
     */
    public boolean closeFile(OpenFile openFile) {
        boolean confirmed = confirmAndSave(openFile);

        if (confirmed) {
            // Shuts down the execution engines and frees resources.
            openFile.close();
            openFiles.remove(openFile);
            Path absPath = openFile.getFile().toAbsolutePath().normalize();
            openFileIndex.remove(absPath.toString());
            fileWatcher.removeFile(absPath);
        }
        return confirmed;
    }

    /**
     * Prompts the user to save {@code openFile} if it has unsaved changes.
     *
     * @param openFile the file to check.
     * @return {@code true} to proceed, {@code false} if cancelled or save failed.
     */
    private boolean confirmAndSave(OpenFile openFile) {
        return switch (confirmSave(openFile)) {
            case JOptionPane.YES_OPTION -> saveFile(openFile, false);
            case JOptionPane.NO_OPTION -> true;
            default -> false;
        };
    }

    /**
     * Prompts if the file is not saved.
     *
     * @return an integer indicating the option selected by the user.
     */
    private int confirmSave(OpenFile openFile) {
        if (openFile.isSaved()) return JOptionPane.NO_OPTION;
        return JOptionPane.showConfirmDialog(this,
                MessageFormat.format(bundle.getString("SaveMessage"), openFile.getFile().getFileName()),
                bundle.getString("SaveTitle"),
                JOptionPane.YES_NO_CANCEL_OPTION);
    }

    /**
     * Saves the file.
     *
     * @param openFile the file to save.
     * @param saveAs   save the file to a new file if true.
     * @return true if the file is saved successfully, false otherwise
     * or the save operation is canceled.
     */
    public boolean saveFile(OpenFile openFile, boolean saveAs) {
        Path oldPath = openFile.getFile() != null
                ? openFile.getFile().toAbsolutePath().normalize() : null;

        if (openFile.getFile() == null || saveAs) {
            fileChooser.setDialogTitle(bundle.getString("SaveNotebook"));
            fileChooser.setFileFilter(new SystemFileChooser.FileNameExtensionFilter(
                    bundle.getString("SmileFile"), SMILE_FILE_EXTENSIONS));
            if (fileChooser.showSaveDialog(this) != SystemFileChooser.APPROVE_OPTION) {
                return false;
            }

            File file = fileChooser.getSelectedFile();
            // Only append a default extension when the chosen name has none.
            if (Paths.getFileExtension(file.toPath()).isEmpty()) {
                file = new File(file.getParentFile(), file.getName() + defaultExtension(oldPath));
            }

            Path path = file.toPath();
            openFile.setFile(path);
        }

        try {
            openFile.save();
            Path newPath = openFile.getFile().toAbsolutePath().normalize();

            // If the path changed (Save As), update index and watcher.
            if (!newPath.equals(oldPath)) {
                if (oldPath != null) {
                    openFileIndex.remove(oldPath.toString());
                    fileWatcher.removeFile(oldPath);
                }
                openFileIndex.put(newPath.toString(), openFile);
                fileWatcher.addFile(newPath);
                fileWatcher.watchDirectory(newPath.getParent());
            }

            // Update the known mod time so our own write is not mistaken
            // for an external change when the WatchService event arrives.
            fileWatcher.recordModTime(newPath);
            return true;
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this,
                    "Failed to save: " + ex.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
        return false;
    }

    /**
     * Returns the extension to append when a Save-As name has none, derived
     * from the current file's extension.
     *
     * @param oldPath the current file path, may be null.
     * @return the extension including the leading dot.
     */
    private static String defaultExtension(Path oldPath) {
        if (oldPath != null) {
            String extension = Paths.getFileExtension(oldPath);
            if (!extension.isEmpty()) {
                return "." + extension;
            }
        }
        return ".jsh";
    }

    /**
     * Returns the current working directory for the workspace.
     *
     * @return the current working directory.
     */
    public Path cwd() {
        return cwd;
    }

    /**
     * Returns the kernel explorer component.
     *
     * @return the kernel explorer component.
     */
    public KernelExplorer explorer() {
        return kernelExplorer;
    }

    /**
     * Returns the Bot explorer component.
     *
     * @return the Bot explorer component.
     */
    public BotExplorer botExplorer() {
        return botExplorer;
    }

    /**
     * Returns the project split pane of explorer and notebook.
     *
     * @return the project split pane of explorer and notebook.
     */
    public JSplitPane project() {
        return project;
    }

    /**
     * Restarts the execution environment and refreshes dependent views.
     */
    public void restart() {
        notebook().ifPresent(notebook -> {
            notebook.restart();
            kernelExplorer.refresh(notebook.kernel());
        });
    }

    /**
     * Called on the Swing EDT when an external change to {@code path} has
     * been detected.  If the tab has no unsaved edits, the file is reloaded
     * silently; otherwise the user is asked, because reloading would discard
     * their in-memory work.
     *
     * @param path the changed file path (absolute, normalized).
     */
    private void handleFileChanged(Path path) {
        OpenFile openFile = openFileIndex.get(path.toString());
        if (openFile == null) return;

        // No in-memory edits to lose, so adopt the disk version without asking.
        if (openFile.isSaved()) {
            reloadFile(openFile, path);
            return;
        }

        String filename = path.getFileName().toString();

        int choice = JOptionPane.showConfirmDialog(
                this,
                MessageFormat.format(bundle.getString("ExternalChangeMessage"), filename),
                bundle.getString("ExternalChangeTitle"),
                JOptionPane.YES_NO_OPTION,
                JOptionPane.QUESTION_MESSAGE);

        if (choice == JOptionPane.YES_OPTION) {
            reloadFile(openFile, path);
        }
    }

    /**
     * Reloads the content of {@code openFile} from disk in place, preserving
     * its position in the tab strip and, for notebooks, its kernel.
     *
     * @param openFile the file to reload.
     * @param path     the file to reload from.
     */
    private void reloadFile(OpenFile openFile, Path path) {
        try {
            openFile.reload();
            // Record updated mod time so the next save isn't mistaken for external change.
            fileWatcher.recordModTime(path);
            logger.info("Reloaded file from disk: {}", path);
            SmileStudio.setStatus(this, MessageFormat.format(
                    bundle.getString("ExternalChangeReloaded"), path.getFileName()));
        } catch (IOException ex) {
            JOptionPane.showMessageDialog(this,
                    "Failed to reload: " + ex.getMessage(),
                    "Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    /**
     * Shuts down the auto-saver, file-change watcher, and all remaining open
     * files (including notebook kernels). Safe to invoke off the Swing EDT
     * during Phase 2 exit or from a JVM shutdown hook.
     */
    public void shutdown() {
        autoSaver.stop();
        List<OpenFile> remaining = List.copyOf(openFiles);
        openFiles.clear();
        openFileIndex.clear();
        for (OpenFile openFile : remaining) {
            try {
                openFile.close();
            } catch (Exception ex) {
                logger.warn("Failed to close {}: {}", openFile.getFile(), ex.getMessage());
            }
        }
        fileWatcher.shutdown();
    }
}
