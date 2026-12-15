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

import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.table.DefaultTableModel;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ioa.llm.client.LLM;
import ioa.llm.tool.AskUserQuestion;
import ioa.llm.tool.TodoWrite;
import ioa.llm.tool.Tool;
import smile.studio.agent.Intent;
import smile.swing.ScrollablePanel;

/**
 * Operations &amp; Review workspace panel for Agent Hub:
 * <ol>
 *   <li><b>Approvals &amp; Batch Draft Queue</b>: inspect pending questions, tool confirmations,
 *       staged multi-channel drafts, and Secure Handoffs; view prior-draft diffs; edit inline;
 *       and resolve individually or in checked batches ({@code Approve},
 *       {@code Always Allow Rule}, {@code Deny}).</li>
 *   <li><b>Run History &amp; Transcripts</b>: inspect {@code IoABotRun} execution history and
 *       view full session transcripts.</li>
 * </ol>
 *
 * @author Haifeng Li
 */
public class BotActivity extends JPanel {
    private static final ResourceBundle bundle = ResourceBundle.getBundle(BotActivity.class.getName(), Locale.getDefault());
    private final JLabel hubStatusLabel = new JLabel(bundle.getString("CheckingHub"));
    private final JButton startHubBtn = new JButton(bundle.getString("StartAttachHub"));
    private final JTabbedPane tabs = new JTabbedPane();

    // Tab 1: Approvals & Batch Draft Queue
    private final JComboBox<String> approvalFilterCombo = new JComboBox<>(new String[]{
            "PENDING", "ALL"
    });
    private final DefaultTableModel approvalsModel = new DefaultTableModel(
            new Object[]{
                    bundle.getString("ColSelect"),
                    bundle.getString("ColId"),
                    bundle.getString("ColKind"),
                    bundle.getString("ColPersona"),
                    bundle.getString("ColRoutine"),
                    bundle.getString("ColChannel"),
                    bundle.getString("ColRecipient"),
                    bundle.getString("ColSubject"),
                    bundle.getString("ColStatus"),
                    bundle.getString("ColExpires")
            }, 0) {
        @Override
        public Class<?> getColumnClass(int columnIndex) {
            return columnIndex == 0 ? Boolean.class : Object.class;
        }

        @Override
        public boolean isCellEditable(int row, int column) {
            return column == 0;
        }
    };
    private final JTable approvalsTable = new JTable(approvalsModel) {
        @Override
        public String getToolTipText(MouseEvent e) {
            String tip = tableCellTooltip(this, e, 2, 3, 4, 6, 7, 9);
            return tip != null ? tip : super.getToolTipText(e);
        }
    };
    private List<HubClient.BotApprovalItem> currentApprovals = new ArrayList<>();

    // Detail Tabs: Tab 0 = Structured Review & Edit, Tab 1 = Raw JSON (Advanced)
    private final JTabbedPane detailTabs = new JTabbedPane(SwingConstants.TOP);

    // Structured View components
    private static final String CARD_DRAFT = "DRAFT";
    private static final String CARD_PROMPT = "PROMPT";
    private final CardLayout structuredCardLayout = new CardLayout();
    private final JPanel structuredCards = new JPanel(structuredCardLayout);
    private boolean currentItemDraftMode = true;

    // Draft Composer fields (CARD_DRAFT)
    private final JLabel draftMetaLabel = new JLabel(bundle.getString("DraftSelectPrompt"));
    private final JTextField draftToField = new JTextField();
    private final JTextField draftCcField = new JTextField();
    private final JTextField draftSubjectField = new JTextField();
    private final JTextArea draftBodyArea = new JTextArea(7, 30);

    // Prompt / Tool / Question fields (CARD_PROMPT)
    private final JLabel promptMetaLabel = new JLabel(bundle.getString("PromptSelectPrompt"));
    private final JTextArea promptBodyArea = new JTextArea(7, 30);
    private final JTextField promptNoteField = new JTextField();

    // Prior Draft (Diff Baseline) in Structured View (auto-hidden when no previousPayloadJson exists)
    private final JPanel structuredPriorPanel = new JPanel(new BorderLayout(4, 4));
    private final JTextArea structuredPriorArea = new JTextArea(7, 25);
    private JSplitPane structuredDiffSplit;

    // Raw JSON (Advanced) components (auto-hides left baseline when no previousPayloadJson exists)
    private final JPanel rawPriorPanel = new JPanel(new BorderLayout(4, 4));
    private final JTextArea priorDraftArea = new JTextArea(7, 30);
    private final JTextArea editablePayloadArea = new JTextArea(7, 30);
    private JSplitPane rawJsonDiffSplit;

    private final JTextField rulePatternField = new JTextField(20);
    private final JButton approveBtn = new JButton(bundle.getString("ApproveButton"));
    private final JButton alwaysAllowBtn = new JButton(bundle.getString("AlwaysAllowRuleButton"));
    private final JButton denyBtn = new JButton(bundle.getString("DenyButton"));
    private final Map<Long, String> stagedEditsById = new HashMap<>();

    private static final ObjectMapper TOOL_MAPPER = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();
    private static final DateTimeFormatter TIMESTAMP_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Pattern EMAIL_ACCOUNT_PATTERN =
            Pattern.compile("Approve sending outbound email via account '([^']+)'\\?");

    /**
     * Structured, human-friendly representation of an approval item's payload,
     * parsed from {@link HubClient.BotApprovalItem} so users can review and edit
     * drafts or prompts without touching raw JSON.
     *
     * @param draftMode       true when the item is a message/post draft ({@code BATCH_DRAFT}
     *                        or has {@code to}/{@code body} fields or {@code To:}/{@code Subject:} headers).
     * @param header          the prompt or tool header (e.g. {@code "Outbound Email Approval"}).
     * @param account         optional sending account extracted from an outbound email prompt.
     * @param to              recipient(s) for a draft ({@code To:}).
     * @param cc              CC recipient(s) for a draft ({@code Cc:}).
     * @param subject         subject line or title for a draft ({@code Subject:}).
     * @param body            the editable message body (for drafts) or the prompt/question text (for non-drafts).
     * @param browserStateDir optional browser state directory for {@code SECURE_HANDOFF}.
     * @param note            optional user answer or resolution note for non-draft items.
     */
    public record StructuredApprovalPayload(
            boolean draftMode,
            String header,
            String account,
            String to,
            String cc,
            String subject,
            String body,
            String browserStateDir,
            String note
    ) { }

    private record ParsedEmailPrompt(
            String account,
            String to,
            String cc,
            String subject,
            String body
    ) { }

    /**
     * A human-readable conversation turn parsed from {@code conversation.jsonl}.
     *
     * @param prompt the user or routine prompt shown in the {@link Intent} header.
     * @param status optional timestamp or status shown in the {@link Intent} footer.
     * @param output the formatted tool call statuses and assistant Markdown response.
     */
    public record TranscriptTurn(String prompt, String status, String output) { }

    private record RawToolCall(String id, String name, JsonNode arguments) {
        static final RawToolCall EMPTY = new RawToolCall("", "", null);
    }

    // Tab 2: Run History & Transcripts
    private final DefaultTableModel runsModel = new DefaultTableModel(
            new Object[]{
                    bundle.getString("ColRunId"),
                    bundle.getString("ColBot"),
                    bundle.getString("ColRoutine"),
                    bundle.getString("ColPersona"),
                    bundle.getString("ColModel"),
                    bundle.getString("ColStatus"),
                    bundle.getString("ColStartedAt"),
                    bundle.getString("ColSummaryError")
            }, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable runsTable = new JTable(runsModel) {
        @Override
        public String getToolTipText(MouseEvent e) {
            String tip = tableCellTooltip(this, e, 2, 3, 4, 6, 7);
            return tip != null ? tip : super.getToolTipText(e);
        }
    };
    private List<HubClient.BotRunSummary> currentRuns = new ArrayList<>();
    private final JPanel transcriptIntents = new ScrollablePanel();
    private final JScrollPane transcriptScroll = new JScrollPane(transcriptIntents);
    private Long currentTranscriptRunId;
    private String currentTranscriptText;
    private Long displayedApprovalId;
    private String displayedApprovalPayloadJson;

    /**
     * Creates the Bot Activity &amp; Approvals workspace panel.
     *
     * @param initialTab initial tab index (`0` = Approvals, `1` = Runs).
     */
    public BotActivity(int initialTab) {
        this(initialTab, true);
    }

    /**
     * Package-private constructor allowing unit tests to construct the panel
     * without subscribing to the {@link HubManager} singleton or launching an
     * asynchronous Hub refresh.
     */
    BotActivity(int initialTab, boolean autoRefresh) {
        super(new BorderLayout(8, 8));

        initTopBar(autoRefresh);
        tabs.addTab(bundle.getString("TabApprovalQueue"), buildApprovalsTab());
        tabs.addTab(bundle.getString("TabRunHistory"), buildRunsTab());
        selectTab(initialTab);
        add(tabs, BorderLayout.CENTER);

        if (autoRefresh) {
            HubManager.getInstance().addEventListener(this::handleHubEvent);
            refreshAllAsync();
        }
    }

    private void handleHubEvent(HubClient.BotStreamEvent event) {
        if (event == null || event.type() == null) {
            return;
        }
        if ("transcript".equals(event.type()) && event.runId() != null) {
            int row = runsTable.getSelectedRow();
            if (row >= 0 && row < currentRuns.size()) {
                HubClient.BotRunSummary selected = currentRuns.get(row);
                if (event.runId().equals(selected.id())) {
                    loadRunTranscriptAsync(selected);
                }
            }
            return;
        }
        refreshAllAsync();
    }

    /**
     * Selects the given sub-tab index if valid.
     *
     * @param tabIndex tab index (`0` = Approvals, `1` = Runs).
     */
    public final void selectTab(int tabIndex) {
        if (tabIndex >= 0 && tabIndex < tabs.getTabCount()) {
            tabs.setSelectedIndex(tabIndex);
        }
    }

    private void initTopBar(boolean subscribeToHub) {
        JPanel top = new JPanel(new BorderLayout(8, 4));
        top.setBorder(new EmptyBorder(8, 10, 0, 10));

        hubStatusLabel.setFont(hubStatusLabel.getFont().deriveFont(Font.BOLD));
        hubStatusLabel.setMinimumSize(new Dimension(0, 0));
        top.add(hubStatusLabel, BorderLayout.CENTER);

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        startHubBtn.setVisible(false);
        startHubBtn.addActionListener(e -> Thread.ofPlatform().name("hub-ui-start").daemon(true).start(() -> {
            HubManager.getInstance().start();
            SwingUtilities.invokeLater(this::refreshAllAsync);
        }));
        if (subscribeToHub) {
            HubManager.getInstance().addStartListener(p -> updateHubStatus(true, HubManager.getInstance().baseUrl(),
                    currentApprovals.stream().filter(a -> "PENDING".equals(a.status())).count()));
            HubManager.getInstance().addStopListener(p -> refreshAllAsync());
        }

        JButton configBtn = new JButton(bundle.getString("BotRoutinesButton"));
        configBtn.addActionListener(e -> openRoutineInBotManager(selectedRoutineId()));
        JButton refreshBtn = new JButton(bundle.getString("RefreshButton"));
        refreshBtn.addActionListener(e -> refreshAllAsync());

        actions.add(startHubBtn);
        actions.add(configBtn);
        actions.add(refreshBtn);
        top.add(actions, BorderLayout.EAST);

        add(top, BorderLayout.NORTH);
    }

    /**
     * Returns the routine ID of the currently selected row in the active tab
     * (Approvals or Run History), or {@code null} if no row with a routine ID is selected.
     *
     * @return the selected routine ID, or {@code null}.
     */
    public String selectedRoutineId() {
        if (tabs.getSelectedIndex() == 1) {
            int row = runsTable.getSelectedRow();
            if (row >= 0 && row < currentRuns.size()) {
                String rId = currentRuns.get(row).routineId();
                if (rId != null && !rId.isBlank()) {
                    return rId;
                }
            }
        } else {
            int row = approvalsTable.getSelectedRow();
            if (row >= 0 && row < currentApprovals.size()) {
                String rId = currentApprovals.get(row).routineId();
                if (rId != null && !rId.isBlank()) {
                    return rId;
                }
            }
        }
        return null;
    }

    private void openRoutineInBotManager(String routineId) {
        var ws = (smile.studio.workspace.Workspace) SwingUtilities.getAncestorOfClass(
                smile.studio.workspace.Workspace.class, this);
        if (ws != null) {
            ws.openBotManager(routineId);
        }
    }

    private void attachRoutineNavigationListener(JTable table, int routineColumnIndex) {
        table.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    showRoutineContextMenu(e, table);
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (e.isPopupTrigger()) {
                    showRoutineContextMenu(e, table);
                }
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 2) {
                    int row = table.rowAtPoint(e.getPoint());
                    int col = table.columnAtPoint(e.getPoint());
                    if (row >= 0 && col >= 0) {
                        int modelCol = table.convertColumnIndexToModel(col);
                        if (table == runsTable || modelCol == routineColumnIndex) {
                            table.setRowSelectionInterval(row, row);
                            openRoutineInBotManager(selectedRoutineId());
                        }
                    }
                }
            }
        });
    }

    private void showRoutineContextMenu(MouseEvent e, JTable table) {
        int row = table.rowAtPoint(e.getPoint());
        if (row >= 0) {
            table.setRowSelectionInterval(row, row);
        }
        String routineId = selectedRoutineId();
        JPopupMenu popup = new JPopupMenu();
        String label = (routineId != null && !routineId.isBlank())
                ? MessageFormat.format(bundle.getString("ConfigureRoutineMenu"), routineId)
                : bundle.getString("BotRoutinesButton");
        JMenuItem item = new JMenuItem(label);
        item.addActionListener(ev -> openRoutineInBotManager(routineId));
        popup.add(item);
        popup.show(table, e.getX(), e.getY());
    }

    private JComponent buildApprovalsTab() {
        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.setBorder(new EmptyBorder(8, 8, 8, 8));

        JPanel filterBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        filterBar.add(new JLabel(bundle.getString("FilterStatusLabel")));
        approvalFilterCombo.addActionListener(e -> refreshApprovalsAsync());
        filterBar.add(approvalFilterCombo);

        JButton selectAllDraftsBtn = new JButton(bundle.getString("SelectAllPendingDrafts"));
        selectAllDraftsBtn.addActionListener(e -> toggleSelectAllApprovals());
        filterBar.add(selectAllDraftsBtn);
        panel.add(filterBar, BorderLayout.NORTH);

        approvalsModel.addTableModelListener(e -> {
            if (e.getColumn() == 0 || e.getColumn() == javax.swing.event.TableModelEvent.ALL_COLUMNS) {
                updateApprovalActionButtons();
            }
        });
        approvalsTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        approvalsTable.getColumnModel().getColumn(0).setMaxWidth(55);
        approvalsTable.getColumnModel().getColumn(1).setMaxWidth(60);
        approvalsTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int row = approvalsTable.getSelectedRow();
                if (row >= 0 && row < currentApprovals.size()) {
                    displaySelectedApproval(currentApprovals.get(row));
                }
            }
        });
        attachRoutineNavigationListener(approvalsTable, 4);

        structuredPriorArea.setEditable(false);
        structuredPriorArea.setLineWrap(true);
        structuredPriorArea.setWrapStyleWord(true);
        draftBodyArea.setLineWrap(true);
        draftBodyArea.setWrapStyleWord(true);
        promptBodyArea.setEditable(false);
        promptBodyArea.setLineWrap(true);
        promptBodyArea.setWrapStyleWord(true);

        priorDraftArea.setEditable(false);
        priorDraftArea.setLineWrap(true);
        priorDraftArea.setWrapStyleWord(true);
        editablePayloadArea.setLineWrap(true);
        editablePayloadArea.setWrapStyleWord(true);

        // Build Card 1: Draft Composer (Email / LinkedIn / Community Posts)
        JPanel draftCard = new JPanel(new BorderLayout(6, 6));
        draftCard.setBorder(new EmptyBorder(4, 4, 4, 4));
        JPanel draftHeaderGrid = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(2, 4, 2, 4);
        gbc.anchor = GridBagConstraints.WEST;

        draftMetaLabel.setFont(draftMetaLabel.getFont().deriveFont(Font.BOLD));
        gbc.gridx = 0;
        gbc.gridy = 0;
        gbc.gridwidth = 4;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        draftHeaderGrid.add(draftMetaLabel, gbc);

        gbc.gridwidth = 1;
        gbc.gridy = 1;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        gbc.fill = GridBagConstraints.NONE;
        draftHeaderGrid.add(new JLabel(bundle.getString("ToRecipientLabel")), gbc);
        gbc.gridx = 1;
        gbc.weightx = 0.55;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        draftHeaderGrid.add(draftToField, gbc);

        gbc.gridx = 2;
        gbc.weightx = 0.0;
        gbc.fill = GridBagConstraints.NONE;
        draftHeaderGrid.add(new JLabel(bundle.getString("CcLabel")), gbc);
        gbc.gridx = 3;
        gbc.weightx = 0.45;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        draftHeaderGrid.add(draftCcField, gbc);

        gbc.gridy = 2;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        gbc.fill = GridBagConstraints.NONE;
        draftHeaderGrid.add(new JLabel(bundle.getString("SubjectTitleLabel")), gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 3;
        gbc.weightx = 1.0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        draftHeaderGrid.add(draftSubjectField, gbc);

        draftCard.add(draftHeaderGrid, BorderLayout.NORTH);
        JPanel draftBodyPanel = new JPanel(new BorderLayout(2, 2));
        draftBodyPanel.add(new JLabel(bundle.getString("MessageBodyLabel")), BorderLayout.NORTH);
        draftBodyPanel.add(new JScrollPane(draftBodyArea), BorderLayout.CENTER);
        draftCard.add(draftBodyPanel, BorderLayout.CENTER);

        // Build Card 2: Prompt / Tool Confirm / Automation Write / Question / Secure Handoff
        JPanel promptCard = new JPanel(new BorderLayout(6, 6));
        promptCard.setBorder(new EmptyBorder(4, 4, 4, 4));
        promptMetaLabel.setFont(promptMetaLabel.getFont().deriveFont(Font.BOLD));
        promptCard.add(promptMetaLabel, BorderLayout.NORTH);

        JPanel promptCenter = new JPanel(new BorderLayout(2, 2));
        promptCenter.add(new JLabel(bundle.getString("QuestionActionDetailsLabel")), BorderLayout.NORTH);
        promptCenter.add(new JScrollPane(promptBodyArea), BorderLayout.CENTER);
        promptCard.add(promptCenter, BorderLayout.CENTER);

        JPanel promptAnswerBar = new JPanel(new BorderLayout(6, 0));
        promptAnswerBar.add(new JLabel(bundle.getString("AnswerResolutionNoteLabel")), BorderLayout.WEST);
        promptAnswerBar.add(promptNoteField, BorderLayout.CENTER);
        promptCard.add(promptAnswerBar, BorderLayout.SOUTH);

        structuredCards.add(draftCard, CARD_DRAFT);
        structuredCards.add(promptCard, CARD_PROMPT);

        structuredPriorPanel.add(new JLabel(bundle.getString("PreviousDraftBaselineLabel")), BorderLayout.NORTH);
        structuredPriorPanel.add(new JScrollPane(structuredPriorArea), BorderLayout.CENTER);
        structuredPriorPanel.setVisible(false);

        structuredDiffSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, structuredPriorPanel, structuredCards);
        structuredDiffSplit.setResizeWeight(0.40);
        structuredDiffSplit.setDividerSize(0);

        // Tab 2 of detail pane: Raw JSON (Advanced)
        rawPriorPanel.add(new JLabel(bundle.getString("PreviousPayloadJsonLabel")), BorderLayout.NORTH);
        rawPriorPanel.add(new JScrollPane(priorDraftArea), BorderLayout.CENTER);
        rawPriorPanel.setVisible(false);

        JPanel rawRight = new JPanel(new BorderLayout(4, 4));
        rawRight.add(new JLabel(bundle.getString("CurrentEditablePayloadLabel")), BorderLayout.NORTH);
        rawRight.add(new JScrollPane(editablePayloadArea), BorderLayout.CENTER);

        rawJsonDiffSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, rawPriorPanel, rawRight);
        rawJsonDiffSplit.setResizeWeight(0.45);
        rawJsonDiffSplit.setDividerSize(0);

        detailTabs.addTab(bundle.getString("TabStructuredReview"), structuredDiffSplit);
        detailTabs.addTab(bundle.getString("TabRawJson"), rawJsonDiffSplit);
        detailTabs.addChangeListener(e -> {
            int row = approvalsTable.getSelectedRow();
            if (row < 0 || row >= currentApprovals.size()) {
                return;
            }
            HubClient.BotApprovalItem item = currentApprovals.get(row);
            if (detailTabs.getSelectedIndex() == 1) {
                // Sync Structured -> Raw JSON
                editablePayloadArea.setText(serializeStructuredPayload(item, readStructuredFields()));
                editablePayloadArea.setCaretPosition(0);
            } else {
                // Sync Raw JSON -> Structured
                populateStructuredFields(item, parsePayloadString(editablePayloadArea.getText(), item));
            }
        });

        JPanel detailAndActions = new JPanel(new BorderLayout(6, 6));
        detailAndActions.add(detailTabs, BorderLayout.CENTER);

        JPanel actionBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        approveBtn.addActionListener(e -> resolveTargetedApprovals("APPROVE"));
        alwaysAllowBtn.addActionListener(e -> resolveSelectedSingle("ALWAYS_ALLOW_RULE"));
        denyBtn.addActionListener(e -> resolveTargetedApprovals("DENY"));

        String ruleTooltip = bundle.getString("RulePatternTooltip");
        JLabel rulePatternLabel = new JLabel(bundle.getString("RulePatternLabel"));
        rulePatternLabel.setToolTipText(ruleTooltip);
        rulePatternField.setToolTipText(ruleTooltip);
        alwaysAllowBtn.setToolTipText(ruleTooltip);

        actionBar.add(approveBtn);
        actionBar.add(alwaysAllowBtn);
        actionBar.add(rulePatternLabel);
        actionBar.add(rulePatternField);
        actionBar.add(denyBtn);
        detailAndActions.add(actionBar, BorderLayout.SOUTH);

        JSplitPane verticalSplit = new JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                new JScrollPane(approvalsTable),
                detailAndActions
        );
        verticalSplit.setDividerLocation(260);
        panel.add(verticalSplit, BorderLayout.CENTER);
        return panel;
    }

    private JComponent buildRunsTab() {
        JPanel panel = new JPanel(new BorderLayout(6, 6));
        panel.setBorder(new EmptyBorder(8, 8, 8, 8));

        runsTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        runsTable.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        configureRunsTableColumns();
        runsTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                int row = runsTable.getSelectedRow();
                if (row >= 0 && row < currentRuns.size()) {
                    loadRunTranscriptAsync(currentRuns.get(row));
                }
            }
        });
        attachRoutineNavigationListener(runsTable, 2);

        transcriptIntents.setLayout(new BoxLayout(transcriptIntents, BoxLayout.Y_AXIS));
        transcriptScroll.getVerticalScrollBar().setUnitIncrement(18);
        transcriptScroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);

        JPanel transcriptPanel = new JPanel(new BorderLayout(4, 4));
        JPanel transcriptTop = new JPanel(new BorderLayout());
        transcriptTop.add(new JLabel(bundle.getString("SessionTranscriptLabel")), BorderLayout.WEST);
        JButton cancelRunBtn = new JButton(bundle.getString("StopCancelRunButton"));
        cancelRunBtn.addActionListener(e -> cancelSelectedRun());
        transcriptTop.add(cancelRunBtn, BorderLayout.EAST);
        transcriptPanel.add(transcriptTop, BorderLayout.NORTH);
        transcriptPanel.add(transcriptScroll, BorderLayout.CENTER);

        JScrollPane runsScroll = new JScrollPane(
                runsTable,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED
        );
        JSplitPane split = new JSplitPane(
                JSplitPane.VERTICAL_SPLIT,
                runsScroll,
                transcriptPanel
        );
        split.setDividerLocation(280);
        panel.add(split, BorderLayout.CENTER);
        return panel;
    }

    private void configureRunsTableColumns() {
        int[] widths = {55, 85, 175, 115, 130, 120, 165, 520};
        var colModel = runsTable.getColumnModel();
        for (int i = 0; i < widths.length && i < colModel.getColumnCount(); i++) {
            var col = colModel.getColumn(i);
            col.setPreferredWidth(widths[i]);
            if (i == 0) {
                col.setMinWidth(45);
                col.setMaxWidth(80);
            } else if (i == 1) {
                col.setMinWidth(65);
                col.setMaxWidth(130);
            } else if (i == 7) {
                col.setMinWidth(260);
            }
        }
    }

    static String tableCellTooltip(JTable table, MouseEvent e, int... modelColumns) {
        if (table == null || e == null) {
            return null;
        }
        Point p = e.getPoint();
        int rowIndex = table.rowAtPoint(p);
        int colIndex = table.columnAtPoint(p);
        if (rowIndex < 0 || colIndex < 0) {
            return null;
        }
        int modelCol = table.convertColumnIndexToModel(colIndex);
        if (modelColumns != null && modelColumns.length > 0) {
            boolean matched = false;
            for (int c : modelColumns) {
                if (c == modelCol) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                return null;
            }
        }
        int modelRow = table.convertRowIndexToModel(rowIndex);
        Object val = table.getModel().getValueAt(modelRow, modelCol);
        if (val == null || val instanceof Boolean) {
            return null;
        }
        String text = val.toString().strip();
        return text.isEmpty() ? null : formatTooltipHtml(text);
    }

    static String formatTooltipHtml(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String escaped = text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\r\n", "\n")
                .replace("\n", "<br/>");
        if (text.length() > 75 || text.contains("\n")) {
            return "<html><div style='width: 480px;'>" + escaped + "</div></html>";
        }
        return "<html>" + escaped + "</html>";
    }

    /** Package-private accessor for testing the runs table. */
    JTable runsTable() {
        return runsTable;
    }

    /** Package-private accessor for testing the approvals table. */
    JTable approvalsTable() {
        return approvalsTable;
    }

    /** Package-private accessor for testing the Approve button. */
    JButton approveButton() {
        return approveBtn;
    }

    /** Package-private accessor for testing the Deny button. */
    JButton denyButton() {
        return denyBtn;
    }

    /** Package-private accessor for testing the Always Allow Rule button. */
    JButton alwaysAllowButton() {
        return alwaysAllowBtn;
    }

    /** Package-private accessor for testing the Rule Pattern text field. */
    JTextField rulePatternField() {
        return rulePatternField;
    }

    /** Refreshes Hub status, approvals, and runs in a background thread. */
    public final void refreshAllAsync() {
        Thread.ofPlatform().name("bot-activity-refresh").daemon(true).start(() -> {
            HubClient client = HubManager.getInstance().client();
            boolean running = client.isReady();
            String filter = "PENDING".equals(approvalFilterCombo.getSelectedItem()) ? "PENDING" : null;
            List<HubClient.BotApprovalItem> approvals = running ? client.listApprovals(filter, 100) : List.of();
            List<HubClient.BotRunSummary> runs = running ? client.listRuns(null, null, 100) : List.of();
            long pendingCount = approvals.stream().filter(a -> "PENDING".equals(a.status())).count();

            SwingUtilities.invokeLater(() -> {
                updateHubStatus(running, client.baseUrl(), pendingCount);
                populateApprovals(approvals);
                populateRuns(runs);
            });
        });
    }

    /**
     * Updates the top bar status label and toggles the {@code Start / Attach Hub} button
     * so it is only visible when Agent Hub is offline.
     *
     * @param running      whether Agent Hub is running or attached.
     * @param baseUrl      the Agent Hub base URL.
     * @param pendingCount number of pending approval items.
     */
    public void updateHubStatus(boolean running, String baseUrl, long pendingCount) {
        String text = running
                ? MessageFormat.format(bundle.getString("HubRunningStatus"), baseUrl, pendingCount)
                : MessageFormat.format(bundle.getString("HubOfflineStatus"), baseUrl);
        hubStatusLabel.setText(text);
        hubStatusLabel.setToolTipText(text);
        startHubBtn.setVisible(!running);
    }

    /** Returns true when the {@code Start / Attach Hub} button is visible in the top bar. */
    public boolean isStartHubButtonVisible() {
        return startHubBtn.isVisible();
    }

    private void refreshApprovalsAsync() {
        Thread.ofPlatform().name("bot-approvals-refresh").daemon(true).start(() -> {
            HubClient client = HubManager.getInstance().client();
            String filter = "PENDING".equals(approvalFilterCombo.getSelectedItem()) ? "PENDING" : null;
            List<HubClient.BotApprovalItem> approvals = client.isReady() ? client.listApprovals(filter, 100) : List.of();
            SwingUtilities.invokeLater(() -> populateApprovals(approvals));
        });
    }

    /**
     * Populates the approvals table while preserving checked batch boxes, the
     * selected row, and any in-progress draft edits when the selected item is unchanged.
     *
     * @param list the approval items to display.
     */
    public void populateApprovals(List<HubClient.BotApprovalItem> list) {
        if (list.equals(currentApprovals) && approvalsModel.getRowCount() == list.size()) {
            return;
        }
        saveDisplayedEditIfModified();
        Long selectedId = null;
        int prevRow = approvalsTable.getSelectedRow();
        if (prevRow >= 0 && prevRow < currentApprovals.size()) {
            selectedId = currentApprovals.get(prevRow).id();
        }
        Map<Long, Boolean> checkedById = new HashMap<>();
        for (int i = 0; i < approvalsModel.getRowCount() && i < currentApprovals.size(); i++) {
            Long id = currentApprovals.get(i).id();
            if (id != null && Boolean.TRUE.equals(approvalsModel.getValueAt(i, 0))) {
                checkedById.put(id, Boolean.TRUE);
            }
        }
        var validIds = list.stream()
                .map(HubClient.BotApprovalItem::id)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        stagedEditsById.keySet().retainAll(validIds);

        currentApprovals = new ArrayList<>(list);
        approvalsModel.setRowCount(0);
        int selectRow = -1;
        for (int i = 0; i < list.size(); i++) {
            HubClient.BotApprovalItem a = list.get(i);
            Boolean checked = (a.id() != null && checkedById.containsKey(a.id())) ? Boolean.TRUE : Boolean.FALSE;
            approvalsModel.addRow(new Object[]{
                    checked,
                    a.id(),
                    a.kind(),
                    a.persona(),
                    a.routineId(),
                    a.channel(),
                    a.recipient(),
                    a.subject(),
                    a.status(),
                    a.expiresAt()
            });
            if (selectedId != null && selectedId.equals(a.id())) {
                selectRow = i;
            }
        }
        if (!list.isEmpty()) {
            int targetRow = selectRow >= 0 ? selectRow : 0;
            approvalsTable.setRowSelectionInterval(targetRow, targetRow);
            HubClient.BotApprovalItem targetItem = list.get(targetRow);
            boolean sameDisplayed = targetItem.id() != null
                    && targetItem.id().equals(displayedApprovalId)
                    && java.util.Objects.equals(targetItem.payloadJson(), displayedApprovalPayloadJson);
            if (!sameDisplayed) {
                displaySelectedApproval(targetItem);
            }
        } else {
            displayedApprovalId = null;
            displayedApprovalPayloadJson = null;
        }
        updateApprovalActionButtons();
    }

    private void saveDisplayedEditIfModified() {
        if (displayedApprovalId == null) {
            return;
        }
        HubClient.BotApprovalItem prevItem = currentApprovals.stream()
                .filter(a -> displayedApprovalId.equals(a.id()))
                .findFirst()
                .orElse(null);
        if (prevItem == null) {
            return;
        }
        String currentJson;
        boolean modified;
        if (detailTabs.getSelectedIndex() == 1) {
            currentJson = editablePayloadArea.getText().trim();
            String origFormatted = formatPayloadForDisplay(prevItem.payloadJson()).trim();
            modified = !currentJson.isEmpty() && !currentJson.equals(origFormatted);
        } else {
            StructuredApprovalPayload currentStructured = readStructuredFieldsFor(prevItem);
            modified = !currentStructured.equals(parseApprovalPayload(prevItem));
            currentJson = modified ? serializeStructuredPayload(prevItem, currentStructured) : "";
        }
        if (modified && !currentJson.isBlank()) {
            stagedEditsById.put(displayedApprovalId, currentJson);
        } else {
            stagedEditsById.remove(displayedApprovalId);
        }
    }

    private void displaySelectedApproval(HubClient.BotApprovalItem item) {
        if (item == null) {
            return;
        }
        if (displayedApprovalId != null && !displayedApprovalId.equals(item.id())) {
            saveDisplayedEditIfModified();
        }
        displayedApprovalId = item.id();
        displayedApprovalPayloadJson = item.payloadJson();
        String effectivePayloadJson = (item.id() != null && stagedEditsById.containsKey(item.id()))
                ? stagedEditsById.get(item.id())
                : item.payloadJson();
        boolean hasPrevious = item.previousPayloadJson() != null && !item.previousPayloadJson().isBlank();

        // Populate Raw JSON tab
        priorDraftArea.setText(hasPrevious
                ? formatPayloadForDisplay(item.previousPayloadJson())
                : bundle.getString("NoPreviousVersion"));
        priorDraftArea.setCaretPosition(0);
        editablePayloadArea.setText(formatPayloadForDisplay(effectivePayloadJson));
        editablePayloadArea.setCaretPosition(0);

        rawPriorPanel.setVisible(hasPrevious);
        if (rawJsonDiffSplit != null) {
            rawJsonDiffSplit.setDividerSize(hasPrevious ? 6 : 0);
            if (hasPrevious) {
                rawJsonDiffSplit.setDividerLocation(0.42);
            }
        }

        // Populate Structured View tab
        structuredPriorArea.setText(hasPrevious ? formatReadablePayload(item.previousPayloadJson(), item) : "");
        structuredPriorArea.setCaretPosition(0);
        structuredPriorPanel.setVisible(hasPrevious);
        if (structuredDiffSplit != null) {
            structuredDiffSplit.setDividerSize(hasPrevious ? 6 : 0);
            if (hasPrevious) {
                structuredDiffSplit.setDividerLocation(0.40);
            }
        }

        StructuredApprovalPayload structured = parsePayloadString(effectivePayloadJson, item);
        populateStructuredFields(item, structured);

        rulePatternField.setText(defaultRulePattern(item, structured));
    }

    /**
     * Computes a meaningful default {@code Rule Pattern} for {@link #rulePatternField}
     * when an approval item is selected, extracting the concrete action line, command,
     * routine summary, or recipient rather than falling back to a generic category header
     * such as {@code "External event action"} or {@code "Outbound Email Approval"}.
     *
     * @param item the approval item.
     * @return the suggested substring/regex pattern for an {@code ALWAYS_ALLOW} rule.
     */
    public static String defaultRulePattern(HubClient.BotApprovalItem item) {
        if (item == null) {
            return "*";
        }
        return defaultRulePattern(item, parseApprovalPayload(item));
    }

    static String defaultRulePattern(HubClient.BotApprovalItem item, StructuredApprovalPayload structured) {
        if (item == null) {
            return "*";
        }
        if (structured != null && structured.draftMode()) {
            String recipient = firstNonBlank(structured.to(), item.recipient());
            if (!recipient.isBlank()) {
                return recipient;
            }
            if (!structured.subject().isBlank() && !isGenericApprovalHeader(structured.subject())) {
                return structured.subject();
            }
        }
        if (structured != null && !structured.body().isBlank()) {
            for (String rawLine : structured.body().replace("\r\n", "\n").split("\n")) {
                String line = rawLine.trim();
                if (!line.isEmpty() && !isGenericApprovalPreamble(line)) {
                    return line;
                }
            }
        }
        if (item.recipient() != null && !item.recipient().isBlank()) {
            return item.recipient().trim();
        }
        if (item.subject() != null && !item.subject().isBlank() && !isGenericApprovalHeader(item.subject())) {
            return item.subject().trim();
        }
        return "*";
    }

    private static boolean isGenericApprovalHeader(String text) {
        if (text == null || text.isBlank()) {
            return true;
        }
        String lower = text.trim().toLowerCase(Locale.ROOT);
        return lower.equals("external event action")
                || lower.equals("outbound email approval")
                || lower.equals("outbound calendar approval")
                || lower.equals("automation write approval")
                || lower.equals("tool call approval")
                || lower.equals("computer use");
    }

    private static boolean isGenericApprovalPreamble(String line) {
        String lower = line.toLowerCase(Locale.ROOT);
        return lower.startsWith("approve this action requested during an external event turn")
                || lower.startsWith("approve modifying bot routine configuration")
                || lower.startsWith("approve sending outbound email")
                || lower.startsWith("approve replying to email")
                || lower.startsWith("approve creating calendar event")
                || lower.startsWith("approve updating calendar event")
                || lower.startsWith("approve deleting calendar event")
                || lower.startsWith("approve responding to calendar invite");
    }

    private void populateStructuredFields(HubClient.BotApprovalItem item, StructuredApprovalPayload structured) {
        currentItemDraftMode = structured.draftMode();
        String kindBadge = item != null && item.kind() != null && !item.kind().isBlank()
                ? "[" + item.kind() + "] "
                : "";
        String personaInfo = item != null && item.persona() != null && !item.persona().isBlank()
                ? "  •  @" + item.persona() + (item.routineId() != null && !item.routineId().isBlank() ? " (" + item.routineId() + ")" : "")
                : "";
        String channelInfo = item != null && item.channel() != null && !item.channel().isBlank()
                ? "  •  " + MessageFormat.format(bundle.getString("ChannelPrefix"), item.channel())
                : "";
        String accountInfo = !structured.account().isBlank()
                ? "  •  " + MessageFormat.format(bundle.getString("AccountPrefix"), structured.account())
                : "";
        String title = !structured.header().isBlank()
                ? structured.header()
                : (item != null && item.subject() != null ? item.subject() : bundle.getString("ApprovalItemDefaultTitle"));

        if (structured.draftMode()) {
            draftMetaLabel.setText(kindBadge + title + channelInfo + accountInfo + personaInfo);
            draftToField.setText(structured.to());
            draftCcField.setText(structured.cc());
            draftSubjectField.setText(structured.subject());
            draftBodyArea.setText(structured.body());
            draftBodyArea.setCaretPosition(0);
            structuredCardLayout.show(structuredCards, CARD_DRAFT);
        } else {
            String stateInfo = !structured.browserStateDir().isBlank()
                    ? "  •  " + MessageFormat.format(bundle.getString("BrowserStatePrefix"), structured.browserStateDir())
                    : "";
            promptMetaLabel.setText(kindBadge + title + personaInfo + stateInfo);
            promptBodyArea.setText(structured.body());
            promptBodyArea.setCaretPosition(0);
            promptNoteField.setText(structured.note());
            structuredCardLayout.show(structuredCards, CARD_PROMPT);
        }
    }

    /**
     * Reads the current state of the Structured Review &amp; Edit fields.
     *
     * @return the current {@link StructuredApprovalPayload} from the UI controls.
     */
    public StructuredApprovalPayload readStructuredFields() {
        int row = approvalsTable.getSelectedRow();
        HubClient.BotApprovalItem item = (row >= 0 && row < currentApprovals.size()) ? currentApprovals.get(row) : null;
        return readStructuredFieldsFor(item);
    }

    private StructuredApprovalPayload readStructuredFieldsFor(HubClient.BotApprovalItem item) {
        StructuredApprovalPayload base = parseApprovalPayload(item);
        if (currentItemDraftMode) {
            return new StructuredApprovalPayload(
                    true,
                    base.header(),
                    base.account(),
                    draftToField.getText().trim(),
                    draftCcField.getText().trim(),
                    draftSubjectField.getText().trim(),
                    draftBodyArea.getText(),
                    base.browserStateDir(),
                    ""
            );
        }
        return new StructuredApprovalPayload(
                false,
                base.header(),
                base.account(),
                base.to(),
                base.cc(),
                base.subject(),
                promptBodyArea.getText(),
                base.browserStateDir(),
                promptNoteField.getText().trim()
        );
    }

    /**
     * Returns the effective edited payload JSON for the currently selected approval row,
     * reading from either the Structured View or the Raw JSON tab depending on which is active.
     *
     * @return the serialized edited payload string.
     */
    public String currentEditedPayloadJson() {
        int row = approvalsTable.getSelectedRow();
        HubClient.BotApprovalItem item = (row >= 0 && row < currentApprovals.size()) ? currentApprovals.get(row) : null;
        if (detailTabs.getSelectedIndex() == 1) {
            return editablePayloadArea.getText().trim();
        }
        String serialized = serializeStructuredPayload(item, readStructuredFields());
        editablePayloadArea.setText(serialized);
        editablePayloadArea.setCaretPosition(0);
        return serialized;
    }

    /** Returns true when the Previous Draft diff baseline panel is visible in Structured View. */
    public boolean isPriorDraftPanelVisible() {
        return structuredPriorPanel.isVisible();
    }

    /** Returns true when the Structured View is currently showing the Draft Composer card. */
    public boolean isDraftComposerActive() {
        return currentItemDraftMode;
    }

    /**
     * Populates the run history table and preserves or initializes the selected row.
     *
     * @param list the run summaries to display.
     */
    public void populateRuns(List<HubClient.BotRunSummary> list) {
        if (list.equals(currentRuns) && runsModel.getRowCount() == list.size()) {
            int row = runsTable.getSelectedRow();
            if (row >= 0 && row < currentRuns.size()) {
                HubClient.BotRunSummary sel = currentRuns.get(row);
                if ("RUNNING".equals(sel.status()) || "WAITING_APPROVAL".equals(sel.status())) {
                    loadRunTranscriptAsync(sel);
                }
            }
            return;
        }
        Long selectedId = null;
        int prevRow = runsTable.getSelectedRow();
        if (prevRow >= 0 && prevRow < currentRuns.size()) {
            selectedId = currentRuns.get(prevRow).id();
        }
        currentRuns = new ArrayList<>(list);
        runsModel.setRowCount(0);
        int selectRow = -1;
        for (int i = 0; i < list.size(); i++) {
            HubClient.BotRunSummary r = list.get(i);
            String summaryOrErr = !r.error().isBlank() ? "ERROR: " + r.error() : r.summary();
            runsModel.addRow(new Object[]{
                    r.id(),
                    r.botId(),
                    r.routineId(),
                    r.persona(),
                    r.modelId(),
                    r.status(),
                    r.startedAt(),
                    summaryOrErr
            });
            if (selectedId != null && selectedId.equals(r.id())) {
                selectRow = i;
            }
        }
        if (!list.isEmpty()) {
            int targetRow = selectRow >= 0 ? selectRow : 0;
            runsTable.setRowSelectionInterval(targetRow, targetRow);
        } else {
            currentTranscriptRunId = null;
            currentTranscriptText = null;
            transcriptIntents.removeAll();
            transcriptIntents.revalidate();
            transcriptIntents.repaint();
        }
    }

    /**
     * Returns true when the currently selected approval item has been modified in
     * either the Structured Review &amp; Edit view or the Raw JSON view.
     *
     * @return true if the user modified the draft, payload, or resolution note.
     */
    public boolean isCurrentApprovalEdited() {
        int row = approvalsTable.getSelectedRow();
        if (row < 0 || row >= currentApprovals.size()) {
            return false;
        }
        HubClient.BotApprovalItem item = currentApprovals.get(row);
        if (detailTabs.getSelectedIndex() == 1) {
            String rawEdited = editablePayloadArea.getText().trim();
            String origFormatted = formatPayloadForDisplay(item.payloadJson()).trim();
            return !rawEdited.isEmpty() && !rawEdited.equals(origFormatted);
        }
        return !readStructuredFields().equals(parseApprovalPayload(item));
    }

    private void toggleSelectAllApprovals() {
        int rowCount = approvalsModel.getRowCount();
        if (rowCount == 0) {
            return;
        }
        boolean allChecked = true;
        for (int i = 0; i < rowCount; i++) {
            if (!Boolean.TRUE.equals(approvalsModel.getValueAt(i, 0))) {
                allChecked = false;
                break;
            }
        }
        Boolean target = allChecked ? Boolean.FALSE : Boolean.TRUE;
        for (int i = 0; i < rowCount; i++) {
            approvalsModel.setValueAt(target, i, 0);
        }
    }

    /**
     * Returns the IDs of all rows currently checked in the {@code Select} column.
     *
     * @return list of checked approval IDs in table order.
     */
    public List<Long> checkedApprovalIds() {
        List<Long> checkedIds = new ArrayList<>();
        for (int i = 0; i < approvalsModel.getRowCount() && i < currentApprovals.size(); i++) {
            if (Boolean.TRUE.equals(approvalsModel.getValueAt(i, 0))) {
                Long id = currentApprovals.get(i).id();
                if (id != null) {
                    checkedIds.add(id);
                }
            }
        }
        return checkedIds;
    }

    /**
     * Returns the approval IDs that {@code Approve} or {@code Deny} will act on:
     * all checked rows when one or more rows are checked, or the single currently
     * highlighted row when no rows are checked. Unselected/unchecked rows are never
     * implicitly included.
     *
     * @return list of targeted approval IDs.
     */
    public List<Long> targetedApprovalIds() {
        List<Long> checked = checkedApprovalIds();
        if (!checked.isEmpty()) {
            return checked;
        }
        int row = approvalsTable.getSelectedRow();
        if (row >= 0 && row < currentApprovals.size()) {
            Long id = currentApprovals.get(row).id();
            if (id != null) {
                return List.of(id);
            }
        }
        return List.of();
    }

    /**
     * Collects all in-progress or staged inline edits for the given target approval IDs.
     *
     * @param targetIds the approval IDs being resolved.
     * @return map of approval ID string to edited payload JSON.
     */
    public Map<String, String> collectEditsForIds(List<Long> targetIds) {
        saveDisplayedEditIfModified();
        Map<String, String> edits = new HashMap<>();
        for (Long id : targetIds) {
            if (id != null && stagedEditsById.containsKey(id)) {
                String edited = stagedEditsById.get(id);
                if (edited != null && !edited.isBlank()) {
                    edits.put(String.valueOf(id), edited);
                }
            }
        }
        return edits;
    }

    private void updateApprovalActionButtons() {
        int checkedCount = checkedApprovalIds().size();
        String approveBase = bundle.getString("ApproveButton");
        String denyBase = bundle.getString("DenyButton");
        if (checkedCount > 0) {
            approveBtn.setText(approveBase + " (" + checkedCount + ")");
            denyBtn.setText(denyBase + " (" + checkedCount + ")");
        } else {
            approveBtn.setText(approveBase);
            denyBtn.setText(denyBase);
        }
        alwaysAllowBtn.setEnabled(checkedCount <= 1);
    }

    private void resolveTargetedApprovals(String decision) {
        List<Long> checkedIds = checkedApprovalIds();
        if (checkedIds.isEmpty()) {
            resolveSelectedSingle(decision);
            return;
        }
        String batchDecision = "APPROVE".equals(decision) ? "ALLOW_ONCE" : decision;
        Map<String, String> edits = "DENY".equals(batchDecision)
                ? Map.of()
                : collectEditsForIds(checkedIds);
        Thread.ofPlatform().name("bot-batch-resolve").daemon(true).start(() -> {
            try {
                HubManager.getInstance().client().batchResolveApprovals(checkedIds, batchDecision, edits);
                SwingUtilities.invokeLater(() -> {
                    checkedIds.forEach(stagedEditsById::remove);
                    refreshAllAsync();
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                        this,
                        MessageFormat.format(bundle.getString("ApprovalErrorMessage"), ex.getMessage()),
                        bundle.getString("ApprovalErrorTitle"),
                        JOptionPane.ERROR_MESSAGE));
            }
        });
    }

    private void resolveSelectedSingle(String decision) {
        int row = approvalsTable.getSelectedRow();
        if (row < 0 || row >= currentApprovals.size()) {
            return;
        }
        HubClient.BotApprovalItem item = currentApprovals.get(row);
        if (item.id() == null) {
            return;
        }
        saveDisplayedEditIfModified();
        String stagedEdit = stagedEditsById.getOrDefault(item.id(), "");
        boolean modified = !stagedEdit.isBlank();
        String edited = modified ? stagedEdit : "";
        String effectiveDecision = decision;
        if ("APPROVE".equals(decision) || "ALLOW_ONCE".equals(decision)) {
            effectiveDecision = modified ? "EDIT_AND_APPROVE" : "ALLOW_ONCE";
        }
        String finalDecision = effectiveDecision;
        String pattern = rulePatternField.getText().trim();
        Thread.ofPlatform().name("bot-approval-resolve").daemon(true).start(() -> {
            try {
                HubManager.getInstance().client().resolveApproval(item.id(), finalDecision, edited, pattern);
                if ("ALWAYS_ALLOW_RULE".equals(finalDecision)) {
                    HubManager.getInstance().fireEvent(new HubClient.BotStreamEvent(
                            "config", item.runId(), item.botId(), item.routineId(), ""));
                }
                SwingUtilities.invokeLater(() -> {
                    stagedEditsById.remove(item.id());
                    refreshAllAsync();
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                        this,
                        MessageFormat.format(bundle.getString("ApprovalErrorMessage"), ex.getMessage()),
                        bundle.getString("ApprovalErrorTitle"),
                        JOptionPane.ERROR_MESSAGE));
            }
        });
    }

    private void loadRunTranscriptAsync(HubClient.BotRunSummary run) {
        if (run == null || run.id() == null) {
            return;
        }
        Thread.ofPlatform().name("bot-transcript-load").daemon(true).start(() -> {
            try {
                String text = readRunTranscript(run);
                SwingUtilities.invokeLater(() -> renderTranscript(text, run));
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> renderTranscriptError("Could not load transcript: " + ex.getMessage(), run));
            }
        });
    }

    private static String readRunTranscript(HubClient.BotRunSummary run) throws IOException, InterruptedException {
        HubClient client = HubManager.getInstance().client();
        if (client.isReady()) {
            try {
                return client.getTranscript(run.id());
            } catch (Exception ex) {
                Optional<String> local = readLocalTranscript(run.conversationPath(), run.startedAt());
                if (local.isPresent()) {
                    return local.get();
                }
                throw ex;
            }
        }
        Optional<String> local = readLocalTranscript(run.conversationPath(), run.startedAt());
        if (local.isPresent()) {
            return local.get();
        }
        return client.getTranscript(run.id());
    }

    static Optional<String> readLocalTranscript(String conversationPath, String startedAt) {
        if (conversationPath == null || conversationPath.isBlank()) {
            return Optional.empty();
        }
        try {
            Path p = Path.of(conversationPath);
            if (Files.isRegularFile(p)) {
                return Optional.of(Files.readString(p, StandardCharsets.UTF_8));
            }
            if (Files.isDirectory(p)) {
                Path direct = p.resolve("conversation.jsonl");
                if (Files.isRegularFile(direct)) {
                    return Optional.of(Files.readString(direct, StandardCharsets.UTF_8));
                }
                try (Stream<Path> dirs = Files.list(p)) {
                    List<Path> candidates = dirs.filter(Files::isDirectory)
                            .map(d -> d.resolve("conversation.jsonl"))
                            .filter(Files::isRegularFile)
                            .toList();
                    if (candidates.isEmpty()) {
                        return Optional.empty();
                    }
                    Instant targetInstant = parseInstantSafe(startedAt);
                    if (targetInstant != null) {
                        DateTimeFormatter sessionFmt = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");
                        Optional<Path> closest = candidates.stream()
                                .filter(c -> parseSessionDirInstant(c.getParent(), sessionFmt).isPresent())
                                .min(java.util.Comparator.comparingLong(c -> Math.abs(
                                        java.time.Duration.between(
                                                targetInstant,
                                                parseSessionDirInstant(c.getParent(), sessionFmt).orElse(targetInstant)
                                        ).toMillis()
                                )));
                        if (closest.isPresent()) {
                            return Optional.of(Files.readString(closest.get(), StandardCharsets.UTF_8));
                        }
                    }
                    Optional<Path> latest = candidates.stream()
                            .max((a, b) -> {
                                try {
                                    return Files.getLastModifiedTime(a).compareTo(Files.getLastModifiedTime(b));
                                } catch (IOException e) {
                                    return 0;
                                }
                            });
                    if (latest.isPresent()) {
                        return Optional.of(Files.readString(latest.get(), StandardCharsets.UTF_8));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return Optional.empty();
    }

    private static Instant parseInstantSafe(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(iso.trim());
        } catch (Exception ex) {
            return null;
        }
    }

    private static Optional<Instant> parseSessionDirInstant(Path sessionDir, DateTimeFormatter fmt) {
        if (sessionDir == null || sessionDir.getFileName() == null) {
            return Optional.empty();
        }
        try {
            LocalDateTime ldt = LocalDateTime.parse(sessionDir.getFileName().toString(), fmt);
            return Optional.of(ldt.atZone(ZoneId.systemDefault()).toInstant());
        } catch (Exception ex) {
            return Optional.empty();
        }
    }

    /**
     * Renders a {@code conversation.jsonl} transcript into read-only {@link Intent}
     * widgets inside {@link #transcriptIntents}.
     *
     * @param jsonl the raw {@code conversation.jsonl} content.
     * @param run   optional run metadata for fallback headers.
     */
    public void renderTranscript(String jsonl, HubClient.BotRunSummary run) {
        Long runId = run != null ? run.id() : null;
        boolean sameRun = runId != null && runId.equals(currentTranscriptRunId);
        if (sameRun && java.util.Objects.equals(jsonl, currentTranscriptText)) {
            return;
        }
        int prevScroll = transcriptScroll.getVerticalScrollBar().getValue();
        currentTranscriptRunId = runId;
        currentTranscriptText = jsonl;

        transcriptIntents.removeAll();
        List<TranscriptTurn> turns = parseTranscript(jsonl);
        if (turns.isEmpty()) {
            String fallbackPrompt = run != null && run.routineId() != null && !run.routineId().isBlank()
                    ? "Routine: " + run.routineId() + (run.persona() != null && !run.persona().isBlank() ? " (@" + run.persona() + ")" : "")
                    : "(No transcript recorded for this run)";
            String fallbackStatus = run != null ? run.status() : "";
            String fallbackOutput = run != null && run.error() != null && !run.error().isBlank()
                    ? "Error: " + run.error()
                    : (run != null && run.summary() != null ? run.summary() : "");
            transcriptIntents.add(createTranscriptIntent(fallbackPrompt, fallbackStatus, fallbackOutput));
        } else {
            for (TranscriptTurn turn : turns) {
                transcriptIntents.add(createTranscriptIntent(turn.prompt(), turn.status(), turn.output()));
            }
        }
        transcriptIntents.add(Box.createVerticalGlue());
        transcriptIntents.revalidate();
        transcriptIntents.repaint();
        int targetScroll = sameRun ? prevScroll : 0;
        SwingUtilities.invokeLater(() -> transcriptScroll.getVerticalScrollBar().setValue(targetScroll));
    }

    private void renderTranscriptError(String errorMessage, HubClient.BotRunSummary run) {
        transcriptIntents.removeAll();
        String prompt = run != null && run.routineId() != null && !run.routineId().isBlank()
                ? "Routine: " + run.routineId()
                : "Transcript Error";
        String status = run != null ? run.status() : "";
        transcriptIntents.add(createTranscriptIntent(prompt, status, "Error: " + errorMessage));
        transcriptIntents.add(Box.createVerticalGlue());
        transcriptIntents.revalidate();
        transcriptIntents.repaint();
    }

    /** Returns the rendered {@link Intent} components in the transcript panel. */
    public List<Intent> transcriptIntentList() {
        List<Intent> list = new ArrayList<>();
        for (Component c : transcriptIntents.getComponents()) {
            if (c instanceof Intent intent) {
                list.add(intent);
            }
        }
        return list;
    }

    private static Intent createTranscriptIntent(String prompt, String status, String output) {
        Intent intent = new Intent(null);
        intent.editor().setText(prompt == null ? "" : prompt);
        intent.editor().setCaretPosition(0);
        intent.setEditable(false);
        if (status != null && !status.isBlank()) {
            String msg = status.strip().replaceAll("\\s+", " ");
            intent.status().setText(msg);
            intent.status().setToolTipText(status);
        }
        if (output != null && !output.isBlank()) {
            String shown = stripBlankLines(output);
            intent.output().print(shown);
            intent.output().setText(shown);
            intent.output().setCaretPosition(0);
            intent.output().highlight();
        }
        return intent;
    }

    /**
     * Pretty-prints a JSON payload string with indentation for human-readable
     * inspection and editing in the Approvals &amp; Batch Draft Queue pane.
     * Non-JSON text or blank strings are returned unchanged.
     *
     * @param payload the raw payload string (compact JSON or plain text).
     * @return the pretty-printed JSON or original text.
     */
    public static String formatPayloadForDisplay(String payload) {
        if (payload == null || payload.isBlank()) {
            return "";
        }
        String trimmed = payload.trim();
        if ((trimmed.startsWith("{") && trimmed.endsWith("}"))
                || (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
            try {
                JsonNode node = TOOL_MAPPER.readTree(trimmed);
                return TOOL_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
            } catch (Exception ignored) {
            }
        }
        return payload;
    }

    /**
     * Parses a {@link HubClient.BotApprovalItem} into a {@link StructuredApprovalPayload}
     * so the UI can display structured form fields (To, Cc, Subject, Body) for drafts
     * or a readable Question / Action card for tool confirmations and questions.
     *
     * @param item the approval item to parse.
     * @return the structured payload model.
     */
    public static StructuredApprovalPayload parseApprovalPayload(HubClient.BotApprovalItem item) {
        if (item == null) {
            return new StructuredApprovalPayload(true, "", "", "", "", "", "", "", "");
        }
        return parsePayloadString(item.payloadJson(), item);
    }

    /**
     * Parses a raw JSON or text payload string in the context of an optional
     * {@link HubClient.BotApprovalItem}.
     *
     * @param rawPayload the JSON or plain-text payload string.
     * @param context    optional approval item metadata (`kind`, `channel`, `recipient`, `subject`).
     * @return the parsed {@link StructuredApprovalPayload}.
     */
    public static StructuredApprovalPayload parsePayloadString(String rawPayload, HubClient.BotApprovalItem context) {
        String kind = context != null && context.kind() != null ? context.kind().trim() : "";
        String channel = context != null && context.channel() != null ? context.channel().trim() : "";
        String ctxRecipient = context != null && context.recipient() != null ? context.recipient().trim() : "";
        String ctxSubject = context != null && context.subject() != null ? context.subject().trim() : "";

        boolean kindIsDraft = "BATCH_DRAFT".equalsIgnoreCase(kind)
                || "email".equalsIgnoreCase(channel)
                || "linkedin".equalsIgnoreCase(channel)
                || "community".equalsIgnoreCase(channel);

        if (rawPayload == null || rawPayload.isBlank()) {
            return new StructuredApprovalPayload(kindIsDraft, "", "", ctxRecipient, "", ctxSubject, "", "", "");
        }

        String trimmed = rawPayload.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                JsonNode node = TOOL_MAPPER.readTree(trimmed);
                if (node != null && node.isObject()) {
                    String header = textValue(node.get("header"));
                    String explicitAccount = textValue(node.get("account"));
                    String explicitTo = textValue(node.get("to"));
                    String explicitCc = textValue(node.get("cc"));
                    String explicitSubject = textValue(node.get("subject"));
                    String explicitBody = textValue(node.get("body"));
                    String question = textValue(node.get("question"));
                    String browserStateDir = textValue(node.get("browserStateDir"));
                    String note = firstNonBlank(textValue(node.get("answer")), textValue(node.get("note")));

                    ParsedEmailPrompt emailPrompt = parseEmailPrompt(question);
                    String hLower = header.toLowerCase(Locale.ROOT);
                    boolean draftMode = kindIsDraft
                            || !explicitBody.isBlank()
                            || !explicitTo.isBlank()
                            || emailPrompt != null
                            || hLower.contains("email approval")
                            || hLower.contains("draft")
                            || hLower.contains("outreach");

                    String account = firstNonBlank(
                            explicitAccount,
                            emailPrompt != null ? emailPrompt.account() : ""
                    );
                    String to = firstNonBlank(
                            explicitTo,
                            emailPrompt != null ? emailPrompt.to() : "",
                            ctxRecipient
                    );
                    String cc = firstNonBlank(
                            explicitCc,
                            emailPrompt != null ? emailPrompt.cc() : ""
                    );
                    String subject = firstNonBlank(
                            explicitSubject,
                            emailPrompt != null ? emailPrompt.subject() : "",
                            ctxSubject,
                            header
                    );
                    String body;
                    if (!explicitBody.isBlank()) {
                        body = explicitBody;
                    } else if (emailPrompt != null) {
                        body = emailPrompt.body();
                    } else if (!question.isBlank()) {
                        body = question;
                    } else {
                        body = formatPayloadForDisplay(rawPayload);
                    }
                    return new StructuredApprovalPayload(
                            draftMode, header, account, to, cc, subject, body, browserStateDir, note
                    );
                }
            } catch (Exception ignored) {
            }
        }

        ParsedEmailPrompt emailPrompt = parseEmailPrompt(rawPayload);
        boolean draftMode = kindIsDraft || emailPrompt != null;
        String account = emailPrompt != null ? emailPrompt.account() : "";
        String to = firstNonBlank(emailPrompt != null ? emailPrompt.to() : "", ctxRecipient);
        String cc = emailPrompt != null ? emailPrompt.cc() : "";
        String subject = firstNonBlank(emailPrompt != null ? emailPrompt.subject() : "", ctxSubject);
        String body = emailPrompt != null ? emailPrompt.body() : rawPayload;
        return new StructuredApprovalPayload(draftMode, "", account, to, cc, subject, body, "", "");
    }

    /**
     * Formats a raw JSON or text payload into a clean, human-readable summary
     * for the Previous Draft (Diff Baseline) pane in Structured View.
     *
     * @param rawPayload the previous payload string.
     * @param context    optional approval item context.
     * @return human-readable formatted text without JSON syntax noise.
     */
    public static String formatReadablePayload(String rawPayload, HubClient.BotApprovalItem context) {
        if (rawPayload == null || rawPayload.isBlank()) {
            return "";
        }
        StructuredApprovalPayload parsed = parsePayloadString(rawPayload, context);
        StringBuilder sb = new StringBuilder();
        if (parsed.draftMode()) {
            if (!parsed.to().isBlank()) {
                sb.append("To: ").append(parsed.to()).append('\n');
            }
            if (!parsed.cc().isBlank()) {
                sb.append("Cc: ").append(parsed.cc()).append('\n');
            }
            if (!parsed.subject().isBlank()) {
                sb.append("Subject: ").append(parsed.subject()).append('\n');
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(parsed.body());
        } else {
            if (!parsed.header().isBlank()) {
                sb.append(parsed.header()).append("\n\n");
            }
            sb.append(parsed.body());
            if (!parsed.browserStateDir().isBlank()) {
                sb.append("\n\nBrowser State Dir: ").append(parsed.browserStateDir());
            }
            if (!parsed.note().isBlank()) {
                sb.append("\n\nAnswer / Note: ").append(parsed.note());
            }
        }
        return sb.toString().strip();
    }

    /**
     * Serializes user edits from the Structured Review &amp; Edit view back into
     * pretty-printed JSON compatible with {@code Agent Hub} and the {@code Email} tool
     * ({@code Email.applyEditedApprovalIfPresent}).
     *
     * @param item   the original approval item (may be null).
     * @param edited the structured field values from the UI.
     * @return pretty-printed JSON payload string.
     */
    public static String serializeStructuredPayload(
            HubClient.BotApprovalItem item,
            StructuredApprovalPayload edited
    ) {
        if (edited == null) {
            return item != null ? formatPayloadForDisplay(item.payloadJson()) : "";
        }
        ObjectNode obj = TOOL_MAPPER.createObjectNode();
        boolean hadQuestionField = false;
        boolean hadEmailPromptInQuestion = false;
        if (item != null && item.payloadJson() != null) {
            String raw = item.payloadJson().trim();
            if (raw.startsWith("{") && raw.endsWith("}")) {
                try {
                    JsonNode existing = TOOL_MAPPER.readTree(raw);
                    if (existing != null && existing.isObject()) {
                        obj = ((ObjectNode) existing).deepCopy();
                        hadQuestionField = obj.has("question");
                        hadEmailPromptInQuestion = parseEmailPrompt(textValue(obj.get("question"))) != null;
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (edited.draftMode()) {
            if (!edited.header().isBlank()) {
                obj.put("header", edited.header());
            }
            if (!edited.account().isBlank()) {
                obj.put("account", edited.account());
            }
            obj.put("to", edited.to());
            if (!edited.cc().isBlank() || obj.has("cc")) {
                obj.put("cc", edited.cc());
            }
            obj.put("subject", edited.subject());
            obj.put("body", edited.body());
            if (hadQuestionField) {
                if (hadEmailPromptInQuestion) {
                    StringBuilder q = new StringBuilder();
                    if (!edited.account().isBlank()) {
                        q.append("Approve sending outbound email via account '")
                                .append(edited.account())
                                .append("'?\n\n");
                    }
                    q.append("To: ").append(edited.to()).append('\n');
                    if (!edited.cc().isBlank()) {
                        q.append("Cc: ").append(edited.cc()).append('\n');
                    }
                    q.append("Subject: ").append(edited.subject()).append("\n\n")
                            .append(edited.body());
                    obj.put("question", q.toString());
                } else {
                    obj.put("question", edited.body());
                }
            }
        } else {
            if (!edited.header().isBlank()) {
                obj.put("header", edited.header());
            }
            obj.put("question", edited.body());
            if (!edited.browserStateDir().isBlank()) {
                obj.put("browserStateDir", edited.browserStateDir());
            }
            if (!edited.note().isBlank()) {
                obj.put("answer", edited.note());
                obj.put("note", edited.note());
            }
        }

        try {
            return TOOL_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(obj);
        } catch (Exception ex) {
            return edited.body();
        }
    }

    private static ParsedEmailPrompt parseEmailPrompt(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String normalized = text.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);
        String account = "";
        String to = null;
        String cc = "";
        String subject = null;
        int bodyStartLine = -1;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (i == 0) {
                Matcher m = EMAIL_ACCOUNT_PATTERN.matcher(line);
                if (m.find()) {
                    account = m.group(1).trim();
                    continue;
                }
            }
            if (to == null && line.startsWith("To:")) {
                to = line.substring("To:".length()).trim();
            } else if (subject == null && line.startsWith("Cc:")) {
                cc = line.substring("Cc:".length()).trim();
            } else if (subject == null && line.startsWith("Subject:")) {
                subject = line.substring("Subject:".length()).trim();
                bodyStartLine = i + 1;
                if (bodyStartLine < lines.length && lines[bodyStartLine].isEmpty()) {
                    bodyStartLine++;
                }
                break;
            }
        }

        if (to == null || subject == null || bodyStartLine < 0) {
            return null;
        }
        StringBuilder body = new StringBuilder();
        for (int i = bodyStartLine; i < lines.length; i++) {
            if (i > bodyStartLine) {
                body.append('\n');
            }
            body.append(lines[i]);
        }
        return new ParsedEmailPrompt(account, to, cc, subject, body.toString());
    }

    /**
     * Parses a {@code conversation.jsonl} session transcript into human-readable
     * {@link TranscriptTurn}s, formatting tool calls the same way {@code ioa} streams
     * tool call status updates to {@code AgentPanel} / {@link Intent}.
     *
     * @param jsonl the raw {@code conversation.jsonl} string.
     * @return the ordered list of conversation turns.
     */
    public static List<TranscriptTurn> parseTranscript(String jsonl) {
        if (jsonl == null || jsonl.isBlank()) {
            return List.of();
        }

        List<TranscriptTurn> turns = new ArrayList<>();
        String currentPrompt = null;
        String currentStatus = "";
        StringBuilder currentOutput = new StringBuilder();

        for (String rawLine : jsonl.split("\\r?\\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }

            JsonNode node;
            try {
                node = TOOL_MAPPER.readTree(line);
            } catch (Exception ex) {
                if (currentPrompt == null) {
                    currentPrompt = "Session Transcript";
                }
                appendSection(currentOutput, line);
                continue;
            }

            if (node == null || !node.isObject()) {
                continue;
            }

            String role = node.path("role").asText("").trim().toLowerCase();
            if ("system".equals(role)) {
                continue;
            }

            String timestamp = formatTimestamp(node.get("timestamp"));
            if ("user".equals(role)) {
                if (currentPrompt != null) {
                    turns.add(new TranscriptTurn(currentPrompt, currentStatus, stripBlankLines(currentOutput.toString())));
                    currentOutput.setLength(0);
                }
                String prompt = stripSystemReminder(textValue(node.get("content")));
                currentPrompt = prompt.isBlank() ? "(Empty prompt)" : prompt;
                currentStatus = timestamp;
            } else if ("tool".equals(role)) {
                if (currentPrompt == null) {
                    currentPrompt = "Session summary";
                    currentStatus = timestamp;
                } else if (currentStatus.isBlank() && !timestamp.isBlank()) {
                    currentStatus = timestamp;
                }
                JsonNode content = node.get("content");
                if (content != null && content.isTextual()) {
                    appendSection(currentOutput, content.asText());
                } else if (content != null && content.isObject()) {
                    JsonNode message = content.get("message");
                    String spoken = spokenText(message);
                    if (!spoken.isBlank()) {
                        appendSection(currentOutput, spoken.strip());
                    }
                    String toolStatus = formatToolCalls(message, content.get("outputs"));
                    if (!toolStatus.isBlank()) {
                        appendToolLines(currentOutput, toolStatus);
                    }
                }
            } else if ("assistant".equals(role)) {
                String text = textValue(node.get("content"));
                if (text.isBlank() && node.has("summary")) {
                    text = node.path("summary").asText("");
                }
                if (currentPrompt == null) {
                    String routineId = node.path("routineId").asText("");
                    String persona = node.path("persona").asText("");
                    if (!routineId.isBlank()) {
                        currentPrompt = "Routine: " + routineId + (persona.isBlank() ? "" : " (@" + persona + ")");
                    } else {
                        currentPrompt = "Session summary";
                    }
                    String statusField = node.path("status").asText("");
                    currentStatus = !statusField.isBlank() ? statusField : timestamp;
                } else if (currentStatus.isBlank() && !timestamp.isBlank()) {
                    currentStatus = timestamp;
                }
                if (!text.isBlank()) {
                    appendSection(currentOutput, text.strip());
                }
            } else if ("error".equals(role)) {
                String text = textValue(node.get("content"));
                if (currentPrompt == null) {
                    currentPrompt = "Error";
                    currentStatus = timestamp;
                }
                if (!text.isBlank()) {
                    appendSection(currentOutput, "Error: " + text.strip());
                }
            }
        }

        if (currentPrompt != null) {
            turns.add(new TranscriptTurn(currentPrompt, currentStatus, stripBlankLines(currentOutput.toString())));
        }
        return turns;
    }

    private static String stripBlankLines(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        return text.replaceFirst("^[\\r\\n]+", "").stripTrailing();
    }

    private static void appendSection(StringBuilder sb, String section) {
        if (section == null || section.isBlank()) {
            return;
        }
        if (!sb.isEmpty()) {
            if (sb.charAt(sb.length() - 1) == '\n') {
                sb.append('\n');
            } else {
                sb.append("\n\n");
            }
        }
        sb.append(section);
    }

    private static void appendToolLines(StringBuilder sb, String toolLines) {
        if (toolLines == null || toolLines.isBlank()) {
            return;
        }
        if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        sb.append(toolLines);
        if (sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
    }

    private static String stripSystemReminder(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return "";
        }
        return prompt.replaceFirst("(?s)^\\s*<system-reminder>.*?</system-reminder>\\s*", "").strip();
    }

    private static String spokenText(JsonNode message) {
        if (message == null || message.isNull() || message.isMissingNode()) {
            return "";
        }
        if (message.isTextual()) {
            return message.asText();
        }
        if (message.isObject()) {
            String text = textValue(message.get("content"));
            if (!text.isBlank()) {
                return text;
            }
            if (LLM.showThinking()) {
                return textValue(message.get("reasoning"));
            }
            return "";
        }
        if (message.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : message) {
                String type = item.path("type").asText("");
                if ("function_call".equals(type) || "tool_use".equals(type)) {
                    continue;
                }
                String text = textValue(item.get("content"));
                if (text.isBlank()) {
                    text = textValue(item.get("text"));
                }
                if (!text.isBlank()) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        return "";
    }

    private static String formatToolCalls(JsonNode message, JsonNode outputs) {
        List<RawToolCall> calls = extractCalls(message);
        List<JsonNode> results = new ArrayList<>();
        if (outputs != null && outputs.isArray()) {
            outputs.forEach(results::add);
        }
        int n = Math.max(calls.size(), results.size());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            RawToolCall call = i < calls.size() ? calls.get(i) : RawToolCall.EMPTY;
            JsonNode result = findResult(results, call.id(), i);
            String rawName = !call.name().isBlank()
                    ? call.name()
                    : (result != null ? result.path("name").asText("") : "");
            boolean success = result == null || !result.has("success") || result.path("success").asBoolean(true);
            String resultOutput = result == null ? "" : result.path("output").asText("");
            if (rawName.isBlank() && (call.arguments() == null || call.arguments().isNull()) && resultOutput.isBlank()) {
                continue;
            }
            String formatted = formatSingleToolCall(rawName, call.arguments(), success, resultOutput);
            if (!formatted.isBlank()) {
                sb.append(formatted);
                if (!formatted.endsWith("\n")) {
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }

    private static JsonNode findResult(List<JsonNode> results, String callId, int fallbackIndex) {
        if (callId != null && !callId.isBlank()) {
            for (JsonNode r : results) {
                if (callId.equals(r.path("id").asText(""))) {
                    return r;
                }
            }
        }
        return fallbackIndex >= 0 && fallbackIndex < results.size() ? results.get(fallbackIndex) : null;
    }

    private static String formatSingleToolCall(String rawName, JsonNode argsNode, boolean success, String resultOutput) {
        String canonicalName = Tool.canonical(rawName).orElse(rawName == null ? "" : rawName.trim());
        Tool tool = deserializeTool(canonicalName, argsNode);
        if (tool != null) {
            if (tool instanceof TodoWrite) {
                return tool.toString();
            }
            if (tool instanceof AskUserQuestion ask) {
                return formatAskUserQuestion(ask, success, resultOutput);
            }
            String desc = tool.toString();
            if (desc == null || desc.isBlank()) {
                desc = canonicalName.isBlank() ? "Tool" : canonicalName;
            }
            return (success ? "  ✅ " : "  ❌ ") + desc;
        }

        // Fallbacks when arguments were not serialized or tool is an MCP tool
        if ("TodoWrite".equals(canonicalName) && resultOutput != null && resultOutput.contains("📝 Current Tasks:")) {
            return resultOutput.substring(resultOutput.indexOf("📝 Current Tasks:")).strip();
        }
        if ("AskUserQuestion".equals(canonicalName)) {
            return formatAskUserQuestion(null, success, resultOutput);
        }
        if (("Edit".equals(canonicalName) || "Write".equals(canonicalName) || "Append".equals(canonicalName))
                && resultOutput != null && resultOutput.startsWith("File '")) {
            int endQuote = resultOutput.indexOf('\'', 6);
            if (endQuote > 6) {
                return (success ? "  ✅ " : "  ❌ ") + canonicalName + " " + resultOutput.substring(6, endQuote);
            }
        }
        String argsSummary = summarizeArguments(argsNode);
        String label = canonicalName.isBlank() ? "Tool" : canonicalName;
        if (!argsSummary.isBlank()) {
            label = label + " " + argsSummary;
        }
        return (success ? "  ✅ " : "  ❌ ") + label;
    }

    private static Tool deserializeTool(String canonicalName, JsonNode argsNode) {
        if (canonicalName == null || canonicalName.isBlank()
                || argsNode == null || argsNode.isNull() || argsNode.isMissingNode()) {
            return null;
        }
        Optional<Tool.Spec> specOpt = Tool.of(canonicalName);
        if (specOpt.isEmpty()) {
            return null;
        }
        Class<? extends Tool> clazz = specOpt.get().clazz();
        try {
            if (argsNode.isTextual()) {
                String json = argsNode.asText();
                if (json == null || json.isBlank()) {
                    return null;
                }
                return TOOL_MAPPER.readValue(json, clazz);
            }
            if (argsNode.isObject()) {
                if (argsNode.isEmpty()) {
                    return null;
                }
                return TOOL_MAPPER.treeToValue(argsNode, clazz);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String formatAskUserQuestion(AskUserQuestion ask, boolean success, String resultOutput) {
        String prefix = success ? "  ✅ " : "  ❌ ";
        if (ask != null && ask.questions != null && !ask.questions.isEmpty()) {
            String qText = ask.questions.stream()
                    .filter(Objects::nonNull)
                    .map(q -> q.question != null && !q.question.isBlank() ? q.question : q.header)
                    .filter(s -> s != null && !s.isBlank())
                    .collect(Collectors.joining("; "));
            if (!qText.isBlank()) {
                return prefix + "AskUserQuestion: " + qText;
            }
        }
        if (resultOutput != null && !resultOutput.isBlank()) {
            String oneLine = resultOutput.replaceFirst("^User has answered your questions:\\s*", "")
                    .replaceFirst("\\s*You can now continue with the user's answers in mind\\.\\s*$", "")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (!oneLine.isBlank()) {
                return prefix + "AskUserQuestion: " + oneLine;
            }
        }
        return prefix + "AskUserQuestion";
    }

    private static String summarizeArguments(JsonNode argsNode) {
        if (argsNode == null || argsNode.isNull() || argsNode.isMissingNode()) {
            return "";
        }
        JsonNode obj = argsNode;
        if (argsNode.isTextual()) {
            String text = argsNode.asText("").trim();
            if (text.isEmpty() || "{}".equals(text)) {
                return "";
            }
            try {
                obj = TOOL_MAPPER.readTree(text);
            } catch (Exception ex) {
                return oneLine(text, 100);
            }
        }
        if (obj != null && obj.isObject()) {
            if (obj.isEmpty()) {
                return "";
            }
            return oneLine(obj.toString(), 100);
        }
        return "";
    }

    private static List<RawToolCall> extractCalls(JsonNode message) {
        if (message == null || message.isNull() || message.isMissingNode()) {
            return List.of();
        }
        List<RawToolCall> calls = new ArrayList<>();
        if (message.isArray()) {
            for (JsonNode item : message) {
                RawToolCall call = toCall(item);
                if (!call.name().isBlank() || call.arguments() != null) {
                    calls.add(call);
                }
            }
            return calls;
        }
        if (message.isObject()) {
            JsonNode toolCalls = message.get("tool_calls");
            if (toolCalls != null && toolCalls.isArray()) {
                for (JsonNode item : toolCalls) {
                    RawToolCall call = toCall(item);
                    if (!call.name().isBlank() || call.arguments() != null) {
                        calls.add(call);
                    }
                }
                return calls;
            }
            RawToolCall call = toCall(message);
            if (!call.name().isBlank() || call.arguments() != null) {
                calls.add(call);
            }
        }
        return calls;
    }

    private static RawToolCall toCall(JsonNode node) {
        if (node == null || !node.isObject()) {
            return RawToolCall.EMPTY;
        }
        JsonNode source = node;
        if (node.get("function") != null && node.get("function").isObject()) {
            source = node.get("function");
        } else if (node.get("tool_use") != null && node.get("tool_use").isObject()) {
            source = node.get("tool_use");
        }
        String name = textValue(source.get("name"));
        String id = firstNonBlank(
                textValue(node.get("id")),
                textValue(node.get("call_id")),
                textValue(source.get("id")),
                textValue(source.get("call_id"))
        );
        JsonNode args = firstPresentNode(
                source.get("arguments"),
                source.get("input"),
                node.get("arguments"),
                node.get("input")
        );
        return new RawToolCall(id, name, args);
    }

    private static JsonNode firstPresentNode(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n != null && !n.isNull() && !n.isMissingNode()) {
                if (n.isTextual() && n.asText("").isBlank()) {
                    continue;
                }
                return n;
            }
        }
        return null;
    }

    private static String textValue(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode item : node) {
                String text = item.isTextual() ? item.asText() : textValue(item.get("text"));
                if (!text.isBlank()) {
                    if (!sb.isEmpty()) {
                        sb.append('\n');
                    }
                    sb.append(text);
                }
            }
            return sb.toString();
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private static String formatTimestamp(JsonNode node) {
        if (node == null || !node.isTextual()) {
            return "";
        }
        String raw = node.asText("").trim();
        if (raw.isEmpty()) {
            return "";
        }
        try {
            Instant instant = Instant.parse(raw);
            return LocalDateTime.ofInstant(instant, ZoneId.systemDefault()).format(TIMESTAMP_FORMATTER);
        } catch (Exception ex) {
            return raw;
        }
    }

    private static String oneLine(String text, int limit) {
        String s = text.replaceAll("\\s+", " ").trim();
        if (s.length() <= limit) {
            return s;
        }
        return s.substring(0, Math.max(0, limit - 3)) + "...";
    }

    private void cancelSelectedRun() {
        int row = runsTable.getSelectedRow();
        if (row < 0 || row >= currentRuns.size()) {
            return;
        }
        Long runId = currentRuns.get(row).id();
        if (runId == null) {
            return;
        }
        Thread.ofPlatform().name("bot-run-cancel").daemon(true).start(() -> {
            try {
                HubManager.getInstance().client().cancelRun(runId);
                SwingUtilities.invokeLater(this::refreshAllAsync);
            } catch (Exception ignored) {
            }
        });
    }
}
