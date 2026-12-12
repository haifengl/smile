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

import com.formdev.flatlaf.*;
import ioa.agent.calendar.CalendarConfig;
import ioa.agent.calendar.CalendarServices;
import ioa.agent.email.EmailConfig;
import ioa.agent.email.EmailServices;
import ioa.agent.email.OAuthClientVault;
import ioa.agent.email.OAuthFlow;
import ioa.agent.email.SharedSecrets;
import ioa.agent.identity.EnterpriseEntitlement;
import ioa.agent.identity.TlsContext;
import ioa.agent.identity.oidc.EnterpriseOidcFlow;
import ioa.agent.identity.oidc.OidcDiscovery;
import ioa.agent.identity.oidc.OidcSession;
import ioa.agent.identity.oidc.OidcTlsSupport;
import ioa.agent.identity.oidc.OidcTokenManager;
import ioa.agent.identity.oidc.SsoConfig;
import ioa.llm.Model;
import ioa.llm.client.LlmConfig;
import photos.sluice.secrets.SecretId;
import photos.sluice.secrets.SecretStatus;
import photos.sluice.secrets.SecretStore;
import photos.sluice.secrets.SecretStoreException;
import smile.studio.bot.HubManager;
import smile.studio.license.LicenseDialog;
import smile.studio.license.LicenseState;
import smile.studio.license.LicenseStore;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.prefs.Preferences;
import java.util.stream.Stream;

/**
 * The application preference and configuration dialog, managing both AI Service
 * settings ({@code llm.json} + {@link SecretStore}) and Email Account settings
 * ({@code email.json} + {@link SecretStore}).
 *
 * @author Haifeng Li
 */
public class SettingsDialog extends JDialog implements ActionListener {
    private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(SettingsDialog.class);
    private static final ResourceBundle bundle = ResourceBundle.getBundle(SettingsDialog.class.getName(), Locale.getDefault());
    public static final String AI_SERVICE_KEY = "aiService";
    public static final String UI_THEME_KEY = "uiTheme";
    public static final String DEFAULT_MODEL_KEY = "defaultModel";
    private static final String API_KEY = "ApiKey";
    private static final String BASE_URL = "BaseUrl";
    private static final String MODEL = "Model";
    // Interactions API is not yet supported on Vertex
    private static final String[] aiServiceOptions = {"OpenAI", "Azure OpenAI", "Anthropic", "Google Gemini", "Google Gemini Enterprise", "Chat Completions Compatible"};
    private static final String[] aiServiceKeys = {"openai", "azureOpenAI", "anthropic", "googleGemini", "googleEnterprise", "chatCompletions"};
    /** OpenAI / Azure — ids from {@link Model} family {@code gpt}. */
    private static final String[] openaiModels = modelIds("gpt");
    /** Anthropic — ids from {@link Model} family {@code claude}. */
    private static final String[] anthropicModels = modelIds("claude");
    /** Gemini — ids from {@link Model} family {@code gemini}. */
    private static final String[] geminiModels = modelIds("gemini");
    /**
     * Chat Completions–compatible / open-weight hosts — non-frontier families
     * registered in {@link Model}.
     */
    private static final String[] otherModels = Stream.of("qwen", "gemma", "phi", "deepseek", "glm", "kimi", "minimax")
            .flatMap(family -> Model.family(family).stream())
            .map(Model::id)
            .toArray(String[]::new);

    private static String[] modelIds(String family) {
        return Model.family(family).stream().map(Model::id).toArray(String[]::new);
    }

    private static final String[] openaiBaseUrls = { "https://api.openai.com/v1" };
    private static final String[] anthropicBaseUrls = { "https://api.anthropic.com" };
    private static final String[] geminiBaseUrls = { "https://generativelanguage.googleapis.com" };
    private static final String[] otherBaseUrls = {
            "http://localhost:8888/v1",     // SMILE Serve
            "http://localhost:11434/v1",    // Ollama
            "http://localhost:8080/v1",     // Llama.cpp or LocalAI
            "http://localhost:1234/v1",     // LM Studio
            "http://localhost:8000/v1",     // vLLM or SGLang
            "https://api.orcarouter.ai/v1", // OrcaRouter
            "https://openrouter.ai/api/v1"  // OpenRouter
    };
    private LlmConfig llmConfig;
    private final Map<String, String> pendingLlmSecrets = new LinkedHashMap<>();
    private final Map<String, String> initialSecrets = new LinkedHashMap<>();
    private boolean suppressLlmComboEvents = false;
    private String currentLlmServiceName = "";
    private final JComboBox<String> llmServiceCombo = new JComboBox<>();
    private final JCheckBox llmDefaultCheck = new JCheckBox(bundle.getString("ServiceDefault"));
    private final JTextField llmServiceNameField = new JTextField(18);
    private final JComboBox<String> llmProviderCombo = new JComboBox<>(aiServiceOptions);
    private final JLabel llmApiKeyLabel = new JLabel(bundle.getString("APIKey"));
    private final CardLayout llmCredentialCardLayout = new CardLayout();
    private final JPanel llmCredentialHolder = new JPanel(llmCredentialCardLayout);
    private final JPasswordField llmApiKeyField = new JPasswordField(24);
    private final JTextField llmProjectField = new JTextField(24);
    private final JLabel llmSecretStatusLabel = new JLabel();
    private final JLabel llmBaseUrlLabel = new JLabel(bundle.getString("BaseUrl"));
    private final JComboBox<String> llmBaseUrlField = new JComboBox<>();
    private final JComboBox<String> llmModelField = new JComboBox<>();
    // AI Services Enterprise OIDC SSO controls (license-gated)
    private final JLabel llmAuthModeLabel = new JLabel(bundle.getString("AuthMode"));
    private final JComboBox<String> llmAuthModeCombo = new JComboBox<>(new String[]{
            bundle.getString("AuthModeApiKey"),
            bundle.getString("AuthModeOidc")
    });
    private final JLabel llmSsoProfileLabel = new JLabel(bundle.getString("OidcProfile"));
    private final JComboBox<String> llmSsoProfileCombo = new JComboBox<>();
    private final JLabel llmOidcResourceLabel = new JLabel(bundle.getString("OidcResource"));
    private final JTextField llmOidcResourceField = new JTextField(22);
    private final JLabel llmOidcScopesLabel = new JLabel(bundle.getString("OidcScopes"));
    private final JTextField llmOidcScopesField = new JTextField(22);
    private final Preferences prefs;
    private final SecretStore secrets;
    private final BooleanSupplier commercialEntitled;
    private final Runnable licenseDialogOpener;
    private final JTabbedPane tabs = new JTabbedPane();
    private int enterpriseSsoTabIndex = -1;

    // Agent Hub tab fields
    private final JCheckBox hubAutoStartCheck = new JCheckBox(bundle.getString("HubAutoStart"), true);
    private final JTextField hubHostField = new JTextField(StudioConfig.DEFAULT_HOST, 20);
    private final JSpinner hubPortSpinner =
            new JSpinner(new SpinnerNumberModel(StudioConfig.DEFAULT_HUB_PORT, 1, 65535, 1));
    private final JLabel hubBaseUrlLabel = new JLabel(bundle.getString("HubBaseUrl"));
    private final JTextField hubBaseUrlField = new JTextField(24);
    private final JLabel hubAuthModeLabel = new JLabel(bundle.getString("AuthMode"));
    private final JComboBox<String> hubAuthModeCombo = new JComboBox<>(new String[]{
            bundle.getString("AuthModeStaticToken"),
            bundle.getString("AuthModeOidc")
    });
    private final JLabel hubSsoProfileLabel = new JLabel(bundle.getString("OidcProfile"));
    private final JComboBox<String> hubSsoProfileCombo = new JComboBox<>();
    private final JLabel hubOidcResourceLabel = new JLabel(bundle.getString("OidcResource"));
    private final JTextField hubOidcResourceField = new JTextField(24);
    private final JLabel hubAdminTokenLabel = new JLabel(bundle.getString("HubAdminToken"));
    private final JPasswordField hubAdminTokenField = new JPasswordField(24);
    private final JLabel hubAdminTokenStatusLabel = new JLabel();
    private final JCheckBox hubKeepAliveCheck = new JCheckBox(bundle.getString("HubKeepAliveOnExit"), false);
    private StudioConfig.AgentHub initialAgentHubConfig;

    // Enterprise SSO tab state & fields
    private SsoConfig ssoConfig = SsoConfig.empty();
    private final Map<String, String> pendingSsoClientSecrets = new LinkedHashMap<>();
    private final Map<String, String> initialSsoClientSecrets = new LinkedHashMap<>();
    private final Map<String, String> pendingSsoTruststorePasswords = new LinkedHashMap<>();
    private final Map<String, String> initialSsoTruststorePasswords = new LinkedHashMap<>();
    private boolean suppressSsoComboEvents = false;
    private String currentSsoProfileId = "";
    private final CardLayout ssoCardLayout = new CardLayout();
    private final JPanel ssoTabCardHolder = new JPanel(ssoCardLayout);
    private JPanel ssoLockedCard;
    private JPanel ssoEditorCard;
    private final JComboBox<String> ssoProfileCombo = new JComboBox<>();
    private final JCheckBox ssoDefaultCheck = new JCheckBox(bundle.getString("SsoDefault"));
    private final JTextField ssoProfileIdField = new JTextField(16);
    private final JTextField ssoDisplayNameField = new JTextField(18);
    private final JTextField ssoIssuerField = new JTextField(28);
    private final JTextField ssoClientIdField = new JTextField(20);
    private final JComboBox<SsoConfig.AuthMode> ssoAuthModeCombo = new JComboBox<>(SsoConfig.AuthMode.values());
    private final JComboBox<SsoConfig.TokenType> ssoTokenTypeCombo = new JComboBox<>(SsoConfig.TokenType.values());
    private final JTextField ssoScopesField = new JTextField(SsoConfig.DEFAULT_SCOPES, 24);
    private final JTextField ssoAudienceField = new JTextField(20);
    private final JTextField ssoResourceField = new JTextField(24);
    private final JPasswordField ssoClientSecretField = new JPasswordField(24);
    private final JTextField ssoTruststorePathField = new JTextField(22);
    private final JPasswordField ssoTruststorePasswordField = new JPasswordField(18);
    private final JLabel ssoSessionStatusLabel = new JLabel(bundle.getString("SsoStatusNotSignedIn"));
    private final JButton ssoTestDiscoveryButton = new JButton(bundle.getString("SsoTestDiscovery"));
    private final JButton ssoSignInButton = new JButton(bundle.getString("SsoSignIn"));
    private final JButton ssoSignOutButton = new JButton(bundle.getString("SsoSignOut"));

    // Inference Server tab fields
    private final JCheckBox serveAutoStartCheck = new JCheckBox(bundle.getString("ServeAutoStart"), false);
    private final JTextField serveHostField = new JTextField(StudioConfig.DEFAULT_HOST, 20);
    private final JSpinner servePortSpinner =
            new JSpinner(new SpinnerNumberModel(StudioConfig.DEFAULT_PORT, 1, 65535, 1));
    private final JTextField serveModelPathField = new JTextField(StudioConfig.DEFAULT_MODEL_PATH, 24);
    private final JComboBox<String> serveRuntimeCombo = new JComboBox<>(new String[]{
            bundle.getString("ServeRuntimeAll"),
            bundle.getString("ServeRuntimeOnnx"),
            bundle.getString("ServeRuntimeCuda")
    });
    private final JComboBox<String> serveLlmCombo = new JComboBox<>();
    private final JLabel serveHardwareHintLabel = new JLabel(" ");
    private boolean suppressServeComboEvents = false;

    // Email Accounts tab state & fields
    private EmailConfig emailConfig;
    private final Map<String, String> pendingEmailSecrets = new LinkedHashMap<>();
    private final Map<String, String> initialEmailSecrets = new LinkedHashMap<>();
    private boolean suppressEmailComboEvents = false;
    private String currentEmailAccountId = "";
    private final JComboBox<String> emailAccountCombo = new JComboBox<>();
    private final JCheckBox emailDefaultCheck = new JCheckBox(bundle.getString("EmailDefault"));
    private final JCheckBox emailEnabledCheck = new JCheckBox(bundle.getString("EmailEnabled"), true);
    private final JTextField emailAddressField = new JTextField(22);
    private final JTextField emailSenderNameField = new JTextField(18);
    private final JTextField emailDescriptionField = new JTextField(22);
    private final JComboBox<EmailConfig.Provider> emailProviderCombo =
            new JComboBox<>(EmailConfig.Provider.values());
    private final JSpinner emailPollSpinner = new JSpinner(new SpinnerNumberModel(60, 10, 86400, 15));
    private final JTextField emailFolderField = new JTextField("INBOX", 14);
    private final JTextField emailImapHostField = new JTextField(18);
    private final JSpinner emailImapPortSpinner = new JSpinner(new SpinnerNumberModel(993, 1, 65535, 1));
    private final JTextField emailSmtpHostField = new JTextField(18);
    private final JSpinner emailSmtpPortSpinner = new JSpinner(new SpinnerNumberModel(465, 1, 65535, 1));
    private final JCheckBox emailStartTlsCheck = new JCheckBox(bundle.getString("EmailStartTls"), false);
    private final JPasswordField emailSecretField = new JPasswordField(24);
    private final JLabel emailSecretStatusLabel = new JLabel();
    private final JButton emailLoginGoogleButton = new JButton(bundle.getString("OAuthLoginWithGoogle"));
    private final JButton emailLoginMicrosoftButton = new JButton(bundle.getString("OAuthLoginWithMicrosoft"));
    private final JButton emailTestButton = new JButton(bundle.getString("EmailTestConnection"));
    // Email Enterprise BYOA OAuth controls (license-gated)
    private final Map<String, String> pendingEmailClientSecrets = new LinkedHashMap<>();
    private final Map<String, String> initialEmailClientSecrets = new LinkedHashMap<>();
    private final JToggleButton emailByoaToggle = new JToggleButton(bundle.getString("ByoaToggleCollapsed"), false);
    private final JPanel emailByoaFieldsPanel = new JPanel(new GridBagLayout());
    private final JTextField emailByoaClientIdField = new JTextField(20);
    private final JTextField emailByoaTenantIdField = new JTextField(16);
    private final JPasswordField emailByoaClientSecretField = new JPasswordField(22);
    private final JPanel emailByoaCalloutPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));

    // Calendar Accounts tab state & fields
    private CalendarConfig calendarConfig;
    private final Map<String, String> pendingCalendarSecrets = new LinkedHashMap<>();
    private final Map<String, String> initialCalendarSecrets = new LinkedHashMap<>();
    private boolean suppressCalendarComboEvents = false;
    private String currentCalendarAccountId = "";
    private final JComboBox<String> calendarAccountCombo = new JComboBox<>();
    private final JCheckBox calendarDefaultCheck = new JCheckBox(bundle.getString("CalendarDefault"));
    private final JCheckBox calendarEnabledCheck = new JCheckBox(bundle.getString("CalendarEnabled"), true);
    private final JTextField calendarAccountIdField = new JTextField(22);
    private final JComboBox<CalendarConfig.Provider> calendarProviderCombo =
            new JComboBox<>(new CalendarConfig.Provider[]{
                    CalendarConfig.Provider.GOOGLE,
                    CalendarConfig.Provider.MSGRAPH,
                    CalendarConfig.Provider.ICS
            });
    private final JTextField calendarIdField = new JTextField("primary", 18);
    private final JTextField calendarDescriptionField = new JTextField(22);
    private final JSpinner calendarPollSpinner = new JSpinner(new SpinnerNumberModel(300, 15, 86400, 30));
    private final JCheckBox calendarUseEmailCheck = new JCheckBox(bundle.getString("CalendarUseEmailAccount"), true);
    private final JPasswordField calendarSecretField = new JPasswordField(24);
    private final JLabel calendarSecretStatusLabel = new JLabel();
    private final JButton calendarLoginGoogleButton = new JButton(bundle.getString("OAuthLoginWithGoogle"));
    private final JButton calendarLoginMicrosoftButton = new JButton(bundle.getString("OAuthLoginWithMicrosoft"));
    private final JButton calendarTestButton = new JButton(bundle.getString("CalendarTestConnection"));
    // Calendar Enterprise BYOA OAuth controls (license-gated)
    private final Map<String, String> pendingCalendarClientSecrets = new LinkedHashMap<>();
    private final Map<String, String> initialCalendarClientSecrets = new LinkedHashMap<>();
    private final JToggleButton calendarByoaToggle = new JToggleButton(bundle.getString("ByoaToggleCollapsed"), false);
    private final JPanel calendarByoaFieldsPanel = new JPanel(new GridBagLayout());
    private final JTextField calendarByoaClientIdField = new JTextField(20);
    private final JTextField calendarByoaTenantIdField = new JTextField(16);
    private final JPasswordField calendarByoaClientSecretField = new JPasswordField(22);
    private final JPanel calendarByoaCalloutPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));

    /**
     * Constructor using the default application secret store.
     * @param owner the Frame from which the dialog is displayed
     *              or null if this dialog has no owner.
     * @param prefs the application preference and configuration data.
     */
    public SettingsDialog(Frame owner, Preferences prefs) {
        this(owner, prefs, SmileStudio.secrets());
    }

    /**
     * Constructor.
     * @param owner the Frame from which the dialog is displayed
     *              or null if this dialog has no owner.
     * @param prefs the application preference and configuration data.
     * @param secrets the application credential store for API keys.
     */
    public SettingsDialog(Frame owner, Preferences prefs, SecretStore secrets) {
        this(owner, prefs, secrets, EnterpriseEntitlement::isCommercialEntitled, null);
    }

    /**
     * Constructor with explicit commercial entitlement supplier (for license-gated
     * Enterprise SSO and BYOA OAuth controls).
     *
     * @param owner              the Frame from which the dialog is displayed (or null).
     * @param prefs              the application preference and configuration data.
     * @param secrets            the application credential store.
     * @param commercialEntitled supplier returning {@code true} when commercial license is active.
     */
    public SettingsDialog(
            Frame owner,
            Preferences prefs,
            SecretStore secrets,
            BooleanSupplier commercialEntitled
    ) {
        this(owner, prefs, secrets, commercialEntitled, null);
    }

    /**
     * Full constructor with commercial entitlement supplier and optional license dialog opener.
     *
     * @param owner               the Frame from which the dialog is displayed (or null).
     * @param prefs               the application preference and configuration data.
     * @param secrets             the application credential store.
     * @param commercialEntitled  supplier returning {@code true} when commercial license is active.
     * @param licenseDialogOpener optional callback to open {@link LicenseDialog}.
     */
    public SettingsDialog(
            Frame owner,
            Preferences prefs,
            SecretStore secrets,
            BooleanSupplier commercialEntitled,
            Runnable licenseDialogOpener
    ) {
        super(owner, bundle.getString("Title"), true);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setLayout(new BorderLayout());
        this.prefs = prefs;
        this.secrets = secrets;
        this.commercialEntitled = commercialEntitled != null
                ? commercialEntitled
                : EnterpriseEntitlement::isCommercialEntitled;
        this.licenseDialogOpener = licenseDialogOpener != null
                ? licenseDialogOpener
                : () -> {
                    if (owner instanceof SmileStudio studio) {
                        studio.openLicenseDialog(false);
                    } else {
                        LicenseStore store = new LicenseStore(prefs, secrets);
                        LicenseState current = store.load();
                        LicenseDialog dlg = new LicenseDialog(owner, store, current, false);
                        dlg.setVisible(true);
                    }
                };

        this.ssoConfig = SsoConfig.load();
        for (SsoConfig.OidcProfile profile : this.ssoConfig.profiles()) {
            String key = secretKey(profile.id());
            SharedSecrets.resolveSsoClientSecret(secrets, profile.id()).ifPresent(sec -> {
                pendingSsoClientSecrets.put(key, sec);
                initialSsoClientSecrets.put(key, sec);
            });
            SharedSecrets.resolveSsoTruststorePassword(secrets, profile.id()).ifPresent(pwd -> {
                pendingSsoTruststorePasswords.put(key, pwd);
                initialSsoTruststorePasswords.put(key, pwd);
            });
        }

        LlmServices.migratePreferencesSecrets(prefs, secrets);
        this.llmConfig = LlmServices.loadOrMigrateConfig(prefs);
        if (this.llmConfig.services().isEmpty()) {
            this.llmConfig = LlmServices.defaultConfig();
        }
        LlmServices.syncToPreferences(this.llmConfig, prefs);
        for (LlmConfig.ServiceEntry svc : this.llmConfig.services()) {
            LlmServices.secretId(svc.name(), svc.provider())
                    .flatMap(id -> LlmServices.readSecret(secrets, id))
                    .ifPresent(sec -> {
                        pendingLlmSecrets.put(svc.name(), sec);
                        initialSecrets.put(svc.name(), sec);
                    });
        }
        this.emailConfig = EmailConfig.load();
        for (EmailConfig.AccountSpec acc : emailConfig.accounts()) {
            String key = secretKey(acc.emailAddress());
            SharedSecrets.resolveEmailSecret(secrets, acc.emailAddress())
                    .ifPresent(sec -> {
                        pendingEmailSecrets.put(key, sec);
                        initialEmailSecrets.put(key, sec);
                    });
            SharedSecrets.resolveEmailClientSecret(secrets, acc.emailAddress())
                    .ifPresent(sec -> {
                        pendingEmailClientSecrets.put(key, sec);
                        initialEmailClientSecrets.put(key, sec);
                    });
        }
        this.calendarConfig = CalendarConfig.load();
        if (this.calendarConfig.accounts().isEmpty() && !this.emailConfig.accounts().isEmpty()) {
            // Pre-populate linked calendar accounts from any OAuth email accounts (GMAIL / MSGRAPH)
            for (EmailConfig.AccountSpec emailSpec : this.emailConfig.accounts()) {
                CalendarConfig.AccountSpec.fromEmailAccount(emailSpec).ifPresent(calSpec ->
                        this.calendarConfig = this.calendarConfig.withUpsertedAccount(calSpec));
            }
        }
        for (CalendarConfig.AccountSpec acc : calendarConfig.accounts()) {
            String key = secretKey(acc.accountId());
            SharedSecrets.resolveCalendarSecret(secrets, acc.accountId(), false)
                    .ifPresent(sec -> {
                        pendingCalendarSecrets.put(key, sec);
                        initialCalendarSecrets.put(key, sec);
                    });
            SharedSecrets.resolveCalendarClientSecret(secrets, acc.accountId(), false)
                    .ifPresent(sec -> {
                        pendingCalendarClientSecrets.put(key, sec);
                        initialCalendarClientSecrets.put(key, sec);
                    });
        }

        tabs.setBorder(new EmptyBorder(6, 6, 0, 6));
        tabs.addTab(bundle.getString("TabAIServices"), createAiServicesPane());
        tabs.addTab(bundle.getString("TabAgentHub"), createAgentHubPane());
        tabs.addTab(bundle.getString("TabInferenceServer"), createInferenceServerPane());
        tabs.addTab(bundle.getString("TabEmailAccounts"), createEmailAccountsPane());
        tabs.addTab(bundle.getString("TabCalendarAccounts"), createCalendarAccountsPane());
        this.enterpriseSsoTabIndex = tabs.getTabCount();
        tabs.addTab(bundle.getString("TabEnterpriseSso"), createEnterpriseSsoPane());
        refreshEntitlementUi();

        add(tabs, BorderLayout.CENTER);
        add(createButtonPane(), BorderLayout.SOUTH);
        pack();
        setLocationRelativeTo(owner);
    }

    /** Selects the Enterprise SSO tab (e.g. when opened from a session-expired prompt). */
    public void selectEnterpriseSsoTab() {
        if (enterpriseSsoTabIndex >= 0 && enterpriseSsoTabIndex < tabs.getTabCount()) {
            tabs.setSelectedIndex(enterpriseSsoTabIndex);
        }
    }

    private boolean isCommercialEntitled() {
        return commercialEntitled.getAsBoolean();
    }

    private void openLicenseDialogAndRefresh() {
        licenseDialogOpener.run();
        refreshEntitlementUi();
    }

    void refreshEntitlementUi() {
        boolean entitled = isCommercialEntitled();
        ssoCardLayout.show(ssoTabCardHolder, entitled ? "editor" : "locked");
        refreshSsoProfileSelectors();
        updateLlmProviderFieldStates(false);
        updateAgentHubAuthFieldStates();
        updateEmailProviderFieldStates();
        updateCalendarProviderFieldStates();
    }

    private JPanel createAiServicesPane() {
        JPanel pane = new JPanel(new BorderLayout(6, 6));
        pane.setBorder(new EmptyBorder(8, 10, 8, 10));

        JPanel topBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        topBar.add(new JLabel(bundle.getString("Service")));
        llmServiceCombo.setPreferredSize(new Dimension(190, 26));
        llmServiceCombo.addActionListener(e -> {
            if (!suppressLlmComboEvents) {
                commitCurrentLlmServiceForm();
                String selectedName = (String) llmServiceCombo.getSelectedItem();
                if (selectedName != null) {
                    loadLlmServiceForm(selectedName);
                }
            }
        });
        topBar.add(llmServiceCombo);

        JButton addBtn = new JButton(bundle.getString("ServiceAdd"));
        addBtn.addActionListener(e -> addNewLlmService());
        JButton removeBtn = new JButton(bundle.getString("ServiceRemove"));
        removeBtn.addActionListener(e -> removeSelectedLlmService());
        JButton detectBtn = new JButton(bundle.getString("DetectLocalModels"));
        detectBtn.addActionListener(e -> detectLocalLlmServices(true));
        topBar.add(addBtn);
        topBar.add(removeBtn);
        topBar.add(detectBtn);
        topBar.add(llmDefaultCheck);
        pane.add(topBar, BorderLayout.NORTH);

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;

        int r = 0;
        addEmailRow(form, gbc, r++,
                bundle.getString("ServiceName"), llmServiceNameField,
                bundle.getString("ServiceProvider"), llmProviderCombo);

        // License-gated Auth Mode & OIDC Profile row
        llmSsoProfileCombo.setEditable(true);
        gbc.gridy = r++;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        form.add(llmAuthModeLabel, gbc);
        gbc.gridx = 1;
        gbc.weightx = 0.5;
        form.add(llmAuthModeCombo, gbc);
        gbc.gridx = 2;
        gbc.weightx = 0.0;
        form.add(llmSsoProfileLabel, gbc);
        gbc.gridx = 3;
        gbc.weightx = 0.5;
        form.add(llmSsoProfileCombo, gbc);

        gbc.gridy = r++;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        form.add(llmOidcResourceLabel, gbc);
        gbc.gridx = 1;
        gbc.weightx = 0.5;
        form.add(llmOidcResourceField, gbc);
        gbc.gridx = 2;
        gbc.weightx = 0.0;
        form.add(llmOidcScopesLabel, gbc);
        gbc.gridx = 3;
        gbc.weightx = 0.5;
        form.add(llmOidcScopesField, gbc);

        llmAuthModeCombo.addActionListener(e -> {
            if (!suppressLlmComboEvents) {
                updateLlmProviderFieldStates(false);
            }
        });

        llmApiKeyField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        llmCredentialHolder.add(llmApiKeyField, "secret");
        llmCredentialHolder.add(llmProjectField, "project");

        gbc.gridy = r++;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        form.add(llmApiKeyLabel, gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 3;
        gbc.weightx = 1.0;
        form.add(llmCredentialHolder, gbc);
        gbc.gridwidth = 1;

        llmSecretStatusLabel.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        llmSecretStatusLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        gbc.insets = new Insets(0, 4, 4, 4);
        form.add(llmSecretStatusLabel, gbc);
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.gridwidth = 1;

        llmBaseUrlField.setEditable(true);
        gbc.gridy = r++;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        form.add(llmBaseUrlLabel, gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 3;
        gbc.weightx = 1.0;
        form.add(llmBaseUrlField, gbc);
        gbc.gridwidth = 1;

        llmModelField.setEditable(true);
        llmModelField.setToolTipText(bundle.getString("Model"));
        addEmailSingleRow(form, gbc, r, bundle.getString("Model"), llmModelField);

        llmProviderCombo.addActionListener(e -> {
            if (!suppressLlmComboEvents) {
                updateLlmProviderFieldStates(true);
            }
        });

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(form, BorderLayout.NORTH);
        pane.add(wrapper, BorderLayout.CENTER);
        refreshLlmServiceCombo(llmConfig.defaultService());
        // If no Chat Completions models are configured yet, probe loopback endpoints silently in the background.
        boolean hasChatCompletionsModels = llmConfig.services().stream()
                .anyMatch(s -> "chatCompletions".equals(s.provider()) && !s.models().isEmpty());
        if (!hasChatCompletionsModels) {
            detectLocalLlmServices(false);
        }
        return pane;
    }

    /**
     * Merges discovered local OpenAI-compatible endpoints (SMILE Serve, Ogemma, LM Studio)
     * into {@code config}, upserting a {@code chatCompletions} {@link LlmConfig.ServiceEntry}
     * for each responsive server that reports models (or updating the existing entry with
     * matching {@code baseUrl} or {@code serviceName}).
     *
     * @param config    existing LLM configuration.
     * @param endpoints discovered local endpoints.
     * @return updated {@link LlmConfig}.
     */
    static LlmConfig applyDetectedEndpoints(
            LlmConfig config,
            List<LocalLlmDetector.DetectedEndpoint> endpoints) {
        if (config == null || endpoints == null || endpoints.isEmpty()) {
            return config;
        }
        LlmConfig updated = config;
        String firstDetectedName = null;
        for (LocalLlmDetector.DetectedEndpoint ep : endpoints) {
            List<String> models = ep.models();
            Optional<LlmConfig.ServiceEntry> existingByName = updated.findService(ep.serviceName());
            Optional<LlmConfig.ServiceEntry> existingByUrl = updated.services().stream()
                    .filter(s -> "chatCompletions".equals(s.provider())
                            && s.baseUrl().equalsIgnoreCase(ep.baseUrl()))
                    .findFirst();
            LlmConfig.ServiceEntry prior = existingByName.or(() -> existingByUrl).orElse(null);

            if (prior != null && ("chatCompletions".equals(prior.name()) || "Chat Completions Compatible".equals(prior.name()))
                    && prior.models().isEmpty()
                    && !prior.name().equals(ep.serviceName())) {
                updated = updated.withoutService(prior.name());
                prior = null;
            }
            if (models.isEmpty() && prior != null) {
                models = prior.models();
            }
            Optional<LlmConfig.ServiceEntry> emptyDefaultPlaceholder = updated.findService("chatCompletions")
                    .filter(s -> s.models().isEmpty());
            String targetName = prior != null ? prior.name() : ep.serviceName();
            if (prior == null && emptyDefaultPlaceholder.isPresent() && firstDetectedName == null) {
                updated = updated.withoutService(emptyDefaultPlaceholder.get().name());
            }
            List<String> mergedModels = new ArrayList<>();
            if (prior != null) {
                for (String m : prior.models()) {
                    if (!mergedModels.contains(m)) {
                        mergedModels.add(m);
                    }
                }
            }
            for (String m : models) {
                if (!mergedModels.contains(m)) {
                    mergedModels.add(m);
                }
            }
            LlmConfig.ServiceEntry entry = new LlmConfig.ServiceEntry(
                    targetName,
                    "chatCompletions",
                    ep.baseUrl(),
                    null,
                    null,
                    mergedModels
            );
            updated = updated.withUpsertedService(entry);
            if (firstDetectedName == null) {
                firstDetectedName = targetName;
            }
        }
        // If current default service has no models configured, switch default to the first detected local service
        if (firstDetectedName != null) {
            boolean currentDefaultHasModels = updated.findService(updated.defaultService())
                    .map(s -> !s.models().isEmpty())
                    .orElse(false);
            if (!currentDefaultHasModels) {
                updated = updated.withDefaultService(firstDetectedName);
            }
        }
        return updated;
    }

    private void detectLocalLlmServices(boolean interactive) {
        int servePort = ((Number) servePortSpinner.getValue()).intValue();
        Thread.ofVirtual().name("local-llm-detector").start(() -> {
            List<LocalLlmDetector.DetectedEndpoint> detected =
                    LocalLlmDetector.detectDefaultEndpoints(servePort);
            SwingUtilities.invokeLater(() -> {
                if (detected.isEmpty()) {
                    if (interactive) {
                        llmSecretStatusLabel.setText(bundle.getString("DetectLocalNone"));
                    }
                    return;
                }
                commitCurrentLlmServiceForm();
                llmConfig = applyDetectedEndpoints(llmConfig, detected);
                String selectTarget = detected.getFirst().serviceName();
                refreshLlmServiceCombo(selectTarget);
                String summary = detected.stream()
                        .map(ep -> ep.displayName() + " (" + (ep.models().isEmpty() ? ep.baseUrl() : String.join(", ", ep.models())) + ")")
                        .reduce((a, b) -> a + "; " + b)
                        .orElse("");
                llmSecretStatusLabel.setText(MessageFormat.format(bundle.getString("DetectLocalFound"), summary));
            });
        });
    }

    private String selectedLlmProviderKey() {
        int idx = llmProviderCombo.getSelectedIndex();
        if (idx >= 0 && idx < aiServiceKeys.length) {
            return aiServiceKeys[idx];
        }
        Object item = llmProviderCombo.getSelectedItem();
        String key = item == null ? "" : LlmConfig.serviceKeyForLabel(item.toString());
        return key.isEmpty() ? "openai" : key;
    }

    private void selectLlmProviderKey(String providerKey) {
        String key = (providerKey == null || providerKey.isBlank()) ? "openai" : providerKey.trim();
        for (int i = 0; i < aiServiceKeys.length; i++) {
            if (aiServiceKeys[i].equalsIgnoreCase(key) || aiServiceOptions[i].equalsIgnoreCase(key)) {
                llmProviderCombo.setSelectedIndex(i);
                return;
            }
        }
        llmProviderCombo.setSelectedIndex(0);
    }

    private static String comboText(JComboBox<String> combo) {
        Object editorItem = combo.getEditor() != null ? combo.getEditor().getItem() : null;
        if (editorItem != null && !editorItem.toString().isBlank()) {
            return editorItem.toString().trim();
        }
        Object selected = combo.getSelectedItem();
        return selected == null ? "" : selected.toString().trim();
    }

    private static void setComboOptionsAndValue(JComboBox<String> combo, String[] options, String value) {
        combo.removeAllItems();
        if (options != null) {
            for (String opt : options) {
                combo.addItem(opt);
            }
        }
        String text = value == null ? "" : value;
        combo.setSelectedItem(text);
        if (combo.getEditor() != null) {
            combo.getEditor().setItem(text);
        }
    }

    private static boolean supportsLlmOidc(String provider) {
        return "openai".equals(provider)
                || "azureOpenAI".equals(provider)
                || "anthropic".equals(provider)
                || "chatCompletions".equals(provider);
    }

    private void updateLlmProviderFieldStates(boolean applyDefaultBaseUrlWhenBlank) {
        String provider = selectedLlmProviderKey();
        boolean isVertex = "googleEnterprise".equals(provider);
        boolean canUseOidc = isCommercialEntitled() && supportsLlmOidc(provider);
        boolean oidcSelected = canUseOidc && llmAuthModeCombo.getSelectedIndex() == 1;

        llmAuthModeLabel.setVisible(canUseOidc);
        llmAuthModeCombo.setVisible(canUseOidc);
        llmSsoProfileLabel.setVisible(oidcSelected);
        llmSsoProfileCombo.setVisible(oidcSelected);
        llmOidcResourceLabel.setVisible(oidcSelected);
        llmOidcResourceField.setVisible(oidcSelected);
        llmOidcScopesLabel.setVisible(oidcSelected);
        llmOidcScopesField.setVisible(oidcSelected);

        llmApiKeyLabel.setVisible(!oidcSelected);
        llmCredentialHolder.setVisible(!oidcSelected);
        llmApiKeyLabel.setText(bundle.getString(isVertex ? "Project" : "APIKey"));
        llmCredentialCardLayout.show(llmCredentialHolder, isVertex ? "project" : "secret");
        llmSecretStatusLabel.setVisible(!isVertex && !oidcSelected);
        llmBaseUrlLabel.setText(bundle.getString(isVertex ? "Location" : "BaseUrl"));

        String currentBaseUrl = comboText(llmBaseUrlField);
        String currentModel = comboText(llmModelField);

        String[] baseUrls = switch (provider) {
            case "openai" -> openaiBaseUrls;
            case "anthropic" -> anthropicBaseUrls;
            case "googleGemini" -> geminiBaseUrls;
            case "chatCompletions" -> otherBaseUrls;
            default -> new String[0];
        };
        String[] models = switch (provider) {
            case "openai", "azureOpenAI" -> openaiModels;
            case "anthropic" -> anthropicModels;
            case "googleGemini", "googleEnterprise" -> geminiModels;
            case "chatCompletions" -> otherModels;
            default -> new String[0];
        };

        String nextBaseUrl = currentBaseUrl;
        if (applyDefaultBaseUrlWhenBlank && (nextBaseUrl.isEmpty() || isDefaultProviderBaseUrl(nextBaseUrl))) {
            nextBaseUrl = LlmConfig.defaultBaseUrlForProvider(provider);
        }
        setComboOptionsAndValue(llmBaseUrlField, baseUrls, nextBaseUrl);
        setComboOptionsAndValue(llmModelField, models, currentModel);

        String name = llmServiceNameField.getText().trim();
        if (name.isEmpty()) {
            name = currentLlmServiceName.isEmpty() ? provider : currentLlmServiceName;
        }
        Optional<SecretId> secretIdOpt = LlmServices.secretId(name, provider);
        if (secretIdOpt.isPresent()) {
            llmSecretStatusLabel.setText(formatSecretStatus(secrets, secretIdOpt.get()));
        } else {
            llmSecretStatusLabel.setText(" ");
        }
    }

    private static boolean isDefaultProviderBaseUrl(String url) {
        if (url == null || url.isBlank()) {
            return true;
        }
        for (String[] entry : LlmConfig.SERVICES) {
            String def = LlmConfig.defaultBaseUrlForProvider(entry[0]);
            if (!def.isEmpty() && def.equalsIgnoreCase(url.trim())) {
                return true;
            }
        }
        return false;
    }

    private void refreshLlmServiceCombo(String selectName) {
        suppressLlmComboEvents = true;
        try {
            llmServiceCombo.removeAllItems();
            for (LlmConfig.ServiceEntry svc : llmConfig.services()) {
                llmServiceCombo.addItem(svc.name());
            }
            if (!llmConfig.services().isEmpty()) {
                String target = (selectName != null && !selectName.isBlank())
                        ? selectName
                        : llmConfig.services().getFirst().name();
                Optional<LlmConfig.ServiceEntry> found = llmConfig.findService(target);
                String resolvedName = found.map(LlmConfig.ServiceEntry::name)
                        .orElseGet(() -> llmConfig.services().getFirst().name());
                llmServiceCombo.setSelectedItem(resolvedName);
                loadLlmServiceForm(resolvedName);
            } else {
                currentLlmServiceName = "";
                clearLlmServiceForm();
            }
        } finally {
            suppressLlmComboEvents = false;
        }
    }

    private void clearLlmServiceForm() {
        llmServiceNameField.setText("");
        selectLlmProviderKey("chatCompletions");
        llmAuthModeCombo.setSelectedIndex(0);
        setComboOptionsAndValue(llmSsoProfileCombo, ssoProfileIds(), defaultSsoProfileId());
        llmOidcResourceField.setText("");
        llmOidcScopesField.setText("");
        llmApiKeyField.setText("");
        llmProjectField.setText("");
        llmDefaultCheck.setSelected(llmConfig.services().isEmpty());
        setComboOptionsAndValue(llmBaseUrlField, otherBaseUrls, LlmConfig.defaultBaseUrlForProvider("chatCompletions"));
        setComboOptionsAndValue(llmModelField, otherModels, "");
        updateLlmProviderFieldStates(false);
    }

    private void loadLlmServiceForm(String serviceName) {
        Optional<LlmConfig.ServiceEntry> opt = llmConfig.findService(serviceName);
        if (opt.isEmpty()) {
            clearLlmServiceForm();
            return;
        }
        boolean prevSuppress = suppressLlmComboEvents;
        suppressLlmComboEvents = true;
        try {
            LlmConfig.ServiceEntry svc = opt.get();
            currentLlmServiceName = svc.name();
            llmServiceNameField.setText(svc.name());
            selectLlmProviderKey(svc.provider());
            String resolvedDefault = llmConfig.findService(llmConfig.defaultService())
                    .map(LlmConfig.ServiceEntry::name)
                    .orElse(llmConfig.defaultService());
            llmDefaultCheck.setSelected(svc.name().equalsIgnoreCase(resolvedDefault));

            boolean isVertex = "googleEnterprise".equals(svc.provider());
            llmAuthModeCombo.setSelectedIndex(svc.usesOidc() && supportsLlmOidc(svc.provider()) ? 1 : 0);
            String profileVal = (svc.ssoProfile() != null && !svc.ssoProfile().isBlank())
                    ? svc.ssoProfile()
                    : defaultSsoProfileId();
            setComboOptionsAndValue(llmSsoProfileCombo, ssoProfileIds(), profileVal);
            llmOidcResourceField.setText(svc.oidcResource() != null ? svc.oidcResource() : "");
            llmOidcScopesField.setText(svc.oidcScopes() != null ? svc.oidcScopes() : "");
            if (isVertex) {
                llmProjectField.setText(svc.project());
                llmApiKeyField.setText("");
            } else {
                String secret = pendingLlmSecrets.getOrDefault(
                        svc.name(),
                        LlmServices.secretId(svc.name(), svc.provider())
                                .flatMap(id -> LlmServices.readSecret(secrets, id))
                                .orElse("")
                );
                llmApiKeyField.setText(secret);
                llmProjectField.setText("");
            }
            String endpointVal = isVertex
                    ? (!svc.location().isBlank() ? svc.location() : svc.baseUrl())
                    : svc.baseUrl();
            setComboOptionsAndValue(llmBaseUrlField, new String[0], endpointVal);
            setComboOptionsAndValue(llmModelField, new String[0], svc.modelsCsv());
            updateLlmProviderFieldStates(false);
        } finally {
            suppressLlmComboEvents = prevSuppress;
        }
    }

    private LlmConfig.ServiceEntry buildSpecFromLlmForm() {
        String nameText = llmServiceNameField.getText().trim();
        String name = !nameText.isEmpty() ? nameText : currentLlmServiceName;
        if (name.isEmpty()) {
            return null;
        }
        String provider = selectedLlmProviderKey();
        String endpointText = comboText(llmBaseUrlField);
        String modelsText = comboText(llmModelField);
        List<String> models = LlmConfig.parseModelIds(modelsText);

        if ("googleEnterprise".equals(provider)) {
            String project = llmProjectField.getText().trim();
            return new LlmConfig.ServiceEntry(name, provider, "", project, endpointText, models);
        }
        if (isCommercialEntitled() && supportsLlmOidc(provider) && llmAuthModeCombo.getSelectedIndex() == 1) {
            String profile = comboText(llmSsoProfileCombo);
            String resource = llmOidcResourceField.getText().trim();
            String scopes = llmOidcScopesField.getText().trim();
            return new LlmConfig.ServiceEntry(
                    name, provider, endpointText, null, null, models,
                    "oidc",
                    profile.isEmpty() ? null : profile,
                    resource.isEmpty() ? null : resource,
                    scopes.isEmpty() ? null : scopes);
        }
        // When unlicensed, preserve any pre-existing OIDC metadata untouched rather than silently stripping it.
        if (!isCommercialEntitled()) {
            Optional<LlmConfig.ServiceEntry> existing = llmConfig.findService(name);
            if (existing.isPresent() && existing.get().usesOidc()) {
                LlmConfig.ServiceEntry prev = existing.get();
                return new LlmConfig.ServiceEntry(
                        name, provider, endpointText, null, null, models,
                        prev.authMode(), prev.ssoProfile(), prev.oidcResource(), prev.oidcScopes());
            }
        }
        return new LlmConfig.ServiceEntry(name, provider, endpointText, null, null, models);
    }

    private void commitCurrentLlmServiceForm() {
        LlmConfig.ServiceEntry spec = buildSpecFromLlmForm();
        if (spec == null) {
            return;
        }
        if (!currentLlmServiceName.isEmpty() && !currentLlmServiceName.equalsIgnoreCase(spec.name())) {
            llmConfig = llmConfig.withoutService(currentLlmServiceName);
            String prevSecret = pendingLlmSecrets.remove(currentLlmServiceName);
            if (prevSecret != null) {
                pendingLlmSecrets.put(spec.name(), prevSecret);
            }
        }
        llmConfig = llmConfig.withUpsertedService(spec);
        if (llmDefaultCheck.isSelected()) {
            llmConfig = llmConfig.withDefaultService(spec.name());
        }
        if (!"googleEnterprise".equals(spec.provider())) {
            String secretVal = new String(llmApiKeyField.getPassword()).strip();
            pendingLlmSecrets.put(spec.name(), secretVal);
        }
        currentLlmServiceName = spec.name();
    }

    private void addNewLlmService() {
        commitCurrentLlmServiceForm();
        suppressLlmComboEvents = true;
        try {
            currentLlmServiceName = "";
            clearLlmServiceForm();
            llmServiceNameField.requestFocusInWindow();
        } finally {
            suppressLlmComboEvents = false;
        }
    }

    private void removeSelectedLlmService() {
        String name = !llmServiceNameField.getText().trim().isEmpty()
                ? llmServiceNameField.getText().trim()
                : currentLlmServiceName;
        if (name.isEmpty()) {
            return;
        }
        String provider = llmConfig.findService(name)
                .map(LlmConfig.ServiceEntry::provider)
                .orElseGet(this::selectedLlmProviderKey);
        llmConfig = llmConfig.withoutService(name);
        pendingLlmSecrets.remove(name);
        initialSecrets.remove(name);
        LlmServices.deleteSecret(secrets, name, provider);
        refreshLlmServiceCombo(llmConfig.defaultService());
    }

    private void saveLlmConfiguration() {
        commitCurrentLlmServiceForm();
        for (LlmConfig.ServiceEntry svc : llmConfig.services()) {
            Optional<SecretId> secretIdOpt = LlmServices.secretId(svc.name(), svc.provider());
            if (secretIdOpt.isPresent()) {
                String value = pendingLlmSecrets.getOrDefault(svc.name(), "").strip();
                saveServiceSecret(svc.name(), svc.name(), secretIdOpt.get(), value);
            }
        }
        llmConfig.save();
        LlmServices.syncToPreferences(llmConfig, prefs);
    }

    private JPanel createAgentHubPane() {
        StudioConfig.AgentHub cfg = StudioConfig.agentHub(secrets);
        this.initialAgentHubConfig = cfg;
        hubAutoStartCheck.setSelected(cfg.autoStart());
        hubHostField.setText(cfg.host());
        hubPortSpinner.setValue(cfg.port());
        hubBaseUrlField.setText(cfg.baseUrl() != null ? cfg.baseUrl() : "");
        hubAuthModeCombo.setSelectedIndex(cfg.usesOidc() ? 1 : 0);
        hubSsoProfileCombo.setEditable(true);
        setComboOptionsAndValue(hubSsoProfileCombo, ssoProfileIds(),
                cfg.ssoProfile() != null ? cfg.ssoProfile() : defaultSsoProfileId());
        hubOidcResourceField.setText(cfg.oidcResource() != null ? cfg.oidcResource() : "");
        hubAdminTokenField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        hubAdminTokenField.setText(cfg.adminToken());
        hubAdminTokenStatusLabel.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        hubAdminTokenStatusLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        hubAdminTokenStatusLabel.setText(
                formatSecretStatus(secrets, StudioConfig.AGENT_HUB_ADMIN_TOKEN_SECRET));
        hubKeepAliveCheck.setSelected(cfg.keepAliveOnExit());

        hubAuthModeCombo.addActionListener(e -> updateAgentHubAuthFieldStates());

        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(new EmptyBorder(10, 10, 10, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(5, 5, 5, 5);
        gbc.anchor = GridBagConstraints.WEST;

        int row = 0;

        // Row 0: Auto Start
        gbc.gridx = 0;
        gbc.gridy = row++;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubAutoStartCheck, gbc);
        gbc.gridwidth = 1;

        // Row 1: Host
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("HubHost")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(hubHostField, gbc);
        row++;

        // Row 2: Port
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("HubPort")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        JSpinner.NumberEditor hubPortEditor = new JSpinner.NumberEditor(hubPortSpinner, "#");
        hubPortSpinner.setEditor(hubPortEditor);
        form.add(hubPortSpinner, gbc);
        row++;

        // License-gated Remote HTTPS URL & OIDC Auth Mode rows
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubBaseUrlLabel, gbc);
        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(hubBaseUrlField, gbc);
        row++;

        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubAuthModeLabel, gbc);
        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(hubAuthModeCombo, gbc);
        row++;

        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubSsoProfileLabel, gbc);
        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(hubSsoProfileCombo, gbc);
        row++;

        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubOidcResourceLabel, gbc);
        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(hubOidcResourceField, gbc);
        row++;

        // Admin Token
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubAdminTokenLabel, gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(hubAdminTokenField, gbc);
        row++;

        // Admin Token SecretStore status
        gbc.gridx = 1;
        gbc.gridy = row++;
        gbc.insets = new Insets(0, 5, 5, 5);
        form.add(hubAdminTokenStatusLabel, gbc);
        gbc.insets = new Insets(5, 5, 5, 5);

        // Keep Alive On Exit
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(hubKeepAliveCheck, gbc);
        gbc.gridwidth = 1;

        updateAgentHubAuthFieldStates();

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(form, BorderLayout.NORTH);
        return wrapper;
    }

    private void updateAgentHubAuthFieldStates() {
        boolean entitled = isCommercialEntitled();
        boolean oidcSelected = entitled && hubAuthModeCombo.getSelectedIndex() == 1;
        hubBaseUrlLabel.setVisible(entitled);
        hubBaseUrlField.setVisible(entitled);
        hubAuthModeLabel.setVisible(entitled);
        hubAuthModeCombo.setVisible(entitled);
        hubSsoProfileLabel.setVisible(oidcSelected);
        hubSsoProfileCombo.setVisible(oidcSelected);
        hubOidcResourceLabel.setVisible(oidcSelected);
        hubOidcResourceField.setVisible(oidcSelected);
        hubAdminTokenLabel.setVisible(!oidcSelected);
        hubAdminTokenField.setVisible(!oidcSelected);
        hubAdminTokenStatusLabel.setVisible(!oidcSelected);
    }

    private JPanel createInferenceServerPane() {
        StudioConfig.InferenceServer cfg = StudioConfig.inferenceServer();
        serveAutoStartCheck.setSelected(cfg.autoStart());
        serveHostField.setText(cfg.host());
        servePortSpinner.setValue(cfg.port());
        serveModelPathField.setText(cfg.modelPath());

        LocalLlmDetector.HardwareProfile hw = LocalLlmDetector.detectHardware();
        LocalLlmDetector.RuntimeBackend initialBackend = LocalLlmDetector.findCuratedModel(cfg.llm())
                .map(LocalLlmDetector.CuratedModel::backend)
                .orElse(hw.recommendedBackend());
        serveRuntimeCombo.setSelectedIndex(switch (initialBackend) {
            case ONNX_GENAI -> 1;
            case NVIDIA_CUDA -> 2;
            default -> 0;
        });

        serveLlmCombo.setEditable(true);
        refreshServeLlmCatalog(initialBackend, cfg.llm(), hw);

        serveRuntimeCombo.addActionListener(e -> {
            if (!suppressServeComboEvents) {
                LocalLlmDetector.RuntimeBackend backend = selectedServeRuntimeBackend();
                refreshServeLlmCatalog(backend, comboText(serveLlmCombo), hw);
            }
        });

        serveLlmCombo.addActionListener(e -> {
            if (!suppressServeComboEvents) {
                updateServeLlmState(hw);
            }
        });
        Component editorComp = serveLlmCombo.getEditor() != null
                ? serveLlmCombo.getEditor().getEditorComponent()
                : null;
        if (editorComp instanceof JTextField editorField) {
            editorField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { updateServeLlmState(hw); }
                @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { updateServeLlmState(hw); }
                @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { updateServeLlmState(hw); }
            });
        }

        serveHardwareHintLabel.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        serveHardwareHintLabel.setForeground(UIManager.getColor("Label.disabledForeground"));

        JPanel form = new JPanel(new GridBagLayout());
        form.setBorder(new EmptyBorder(10, 10, 10, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(5, 5, 5, 5);
        gbc.anchor = GridBagConstraints.WEST;

        int row = 0;

        // Row 0: Auto Start
        gbc.gridx = 0;
        gbc.gridy = row++;
        gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(serveAutoStartCheck, gbc);
        gbc.gridwidth = 1;

        // Row 1: Host
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("ServeHost")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(serveHostField, gbc);
        row++;

        // Row 2: Port
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("ServePort")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        JSpinner.NumberEditor servePortEditor = new JSpinner.NumberEditor(servePortSpinner, "#");
        servePortSpinner.setEditor(servePortEditor);
        form.add(servePortSpinner, gbc);
        row++;

        // Row 3: Model Path
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("ServeModelPath")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        JPanel modelPathRow = new JPanel(new BorderLayout(6, 0));
        modelPathRow.add(serveModelPathField, BorderLayout.CENTER);
        JButton browseBtn = new JButton(bundle.getString("ServeBrowse"));
        browseBtn.addActionListener(e -> browseServeModelPath());
        modelPathRow.add(browseBtn, BorderLayout.EAST);
        form.add(modelPathRow, gbc);
        row++;

        // Row 4: LLM Runtime filter (All / ONNX GenAI / NVIDIA CUDA)
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("ServeRuntime")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(serveRuntimeCombo, gbc);
        row++;

        // Row 5: LLM Model (Curated selector + custom Hugging Face ID)
        gbc.gridx = 0;
        gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("ServeLlm")), gbc);

        gbc.gridx = 1;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        form.add(serveLlmCombo, gbc);
        row++;

        // Row 6: Hardware & model guidance hint
        gbc.gridx = 1;
        gbc.gridy = row;
        gbc.insets = new Insets(0, 5, 5, 5);
        form.add(serveHardwareHintLabel, gbc);
        gbc.insets = new Insets(5, 5, 5, 5);

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(form, BorderLayout.NORTH);
        return wrapper;
    }

    private LocalLlmDetector.RuntimeBackend selectedServeRuntimeBackend() {
        return switch (serveRuntimeCombo.getSelectedIndex()) {
            case 1 -> LocalLlmDetector.RuntimeBackend.ONNX_GENAI;
            case 2 -> LocalLlmDetector.RuntimeBackend.NVIDIA_CUDA;
            default -> LocalLlmDetector.RuntimeBackend.ALL;
        };
    }

    private void refreshServeLlmCatalog(
            LocalLlmDetector.RuntimeBackend backend,
            String selectedModelId,
            LocalLlmDetector.HardwareProfile hw) {
        boolean prevSuppress = suppressServeComboEvents;
        suppressServeComboEvents = true;
        try {
            List<String> options = new ArrayList<>();
            options.add("");
            for (LocalLlmDetector.CuratedModel cm : LocalLlmDetector.modelsForBackend(backend)) {
                options.add(cm.id());
            }
            setComboOptionsAndValue(serveLlmCombo, options.toArray(String[]::new), selectedModelId);
            serveHardwareHintLabel.setText(LocalLlmDetector.describeModelAndHardware(selectedModelId, hw));
        } finally {
            suppressServeComboEvents = prevSuppress;
        }
    }

    private void updateServeLlmState(LocalLlmDetector.HardwareProfile hw) {
        String current = comboText(serveLlmCombo);
        if (!current.isEmpty()) {
            serveAutoStartCheck.setSelected(true);
        }
        serveHardwareHintLabel.setText(LocalLlmDetector.describeModelAndHardware(current, hw));
    }

    private void browseServeModelPath() {
        JFileChooser chooser = new JFileChooser(serveModelPathField.getText().trim());
        chooser.setFileSelectionMode(JFileChooser.FILES_AND_DIRECTORIES);
        if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION
                && chooser.getSelectedFile() != null) {
            serveModelPathField.setText(chooser.getSelectedFile().getPath());
        }
    }

    private void saveStudioConfiguration() {
        String serveHost = serveHostField.getText().trim();
        int servePort = ((Number) servePortSpinner.getValue()).intValue();
        String serveModelPath = serveModelPathField.getText().trim();
        String serveLlm = comboText(serveLlmCombo);
        StudioConfig.InferenceServer inferenceServer = new StudioConfig.InferenceServer(
                serveAutoStartCheck.isSelected() || !serveLlm.isEmpty(),
                serveHost.isEmpty() ? StudioConfig.DEFAULT_HOST : serveHost,
                servePort > 0 ? servePort : StudioConfig.DEFAULT_PORT,
                serveModelPath.isEmpty() ? StudioConfig.DEFAULT_MODEL_PATH : serveModelPath,
                serveLlm
        );

        String hubHost = hubHostField.getText().trim();
        int hubPort = ((Number) hubPortSpinner.getValue()).intValue();
        String hubToken = new String(hubAdminTokenField.getPassword()).strip();
        String hubBaseUrl;
        String hubSsoProfile;
        String hubOidcResource;
        if (isCommercialEntitled()) {
            String rawBaseUrl = hubBaseUrlField.getText().trim();
            hubBaseUrl = rawBaseUrl.isEmpty() ? null : rawBaseUrl;
            if (hubAuthModeCombo.getSelectedIndex() == 1) {
                String p = comboText(hubSsoProfileCombo);
                String res = hubOidcResourceField.getText().trim();
                hubSsoProfile = p.isEmpty() ? null : p;
                hubOidcResource = res.isEmpty() ? null : res;
            } else {
                hubSsoProfile = null;
                hubOidcResource = null;
            }
        } else {
            hubBaseUrl = initialAgentHubConfig != null ? initialAgentHubConfig.baseUrl() : null;
            hubSsoProfile = initialAgentHubConfig != null ? initialAgentHubConfig.ssoProfile() : null;
            hubOidcResource = initialAgentHubConfig != null ? initialAgentHubConfig.oidcResource() : null;
        }
        StudioConfig.AgentHub agentHub = new StudioConfig.AgentHub(
                hubAutoStartCheck.isSelected(),
                hubHost.isEmpty() ? StudioConfig.DEFAULT_HOST : hubHost,
                hubPort > 0 ? hubPort : StudioConfig.DEFAULT_HUB_PORT,
                hubToken.isEmpty() ? StudioConfig.DEFAULT_HUB_ADMIN_TOKEN : hubToken,
                hubKeepAliveCheck.isSelected(),
                hubBaseUrl,
                hubSsoProfile,
                hubOidcResource
        );

        StudioConfig.save(inferenceServer, agentHub, secrets);
        if (!agentHub.usesOidc() || isCommercialEntitled()) {
            HubManager.getInstance().refreshClient(agentHub);
        }
    }

    private JPanel createEmailAccountsPane() {
        JPanel pane = new JPanel(new BorderLayout(6, 6));
        pane.setBorder(new EmptyBorder(8, 10, 8, 10));

        // Top account selector bar
        JPanel topBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        topBar.add(new JLabel(bundle.getString("EmailAccount")));
        emailAccountCombo.setPreferredSize(new Dimension(190, 26));
        emailAccountCombo.addActionListener(e -> {
            if (!suppressEmailComboEvents) {
                commitCurrentEmailAccountForm();
                String selectedId = (String) emailAccountCombo.getSelectedItem();
                if (selectedId != null) {
                    loadEmailAccountForm(selectedId);
                }
            }
        });
        topBar.add(emailAccountCombo);

        JButton addBtn = new JButton(bundle.getString("EmailAdd"));
        addBtn.addActionListener(e -> addNewEmailAccount());
        JButton removeBtn = new JButton(bundle.getString("EmailRemove"));
        removeBtn.addActionListener(e -> removeSelectedEmailAccount());
        topBar.add(addBtn);
        topBar.add(removeBtn);
        topBar.add(emailDefaultCheck);
        topBar.add(emailEnabledCheck);
        pane.add(topBar, BorderLayout.NORTH);

        // Form grid
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;

        int r = 0;
        addEmailRow(form, gbc, r++,
                bundle.getString("EmailAddress"), emailAddressField,
                bundle.getString("EmailProvider"), emailProviderCombo);
        addEmailRow(form, gbc, r++,
                bundle.getString("EmailSenderName"), emailSenderNameField,
                bundle.getString("EmailDescription"), emailDescriptionField);
        addEmailRow(form, gbc, r++,
                bundle.getString("EmailFolder"), emailFolderField,
                bundle.getString("EmailPollInterval"), emailPollSpinner);
        addEmailRow(form, gbc, r++,
                bundle.getString("EmailImapHost"), emailImapHostField,
                bundle.getString("EmailImapPort"), emailImapPortSpinner);
        addEmailRow(form, gbc, r++,
                bundle.getString("EmailSmtpHost"), emailSmtpHostField,
                bundle.getString("EmailSmtpPort"), emailSmtpPortSpinner);

        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(emailStartTlsCheck, gbc);
        gbc.gridwidth = 1;

        emailSecretField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        gbc.gridx = 0;
        gbc.gridy = r;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("EmailSecret")), gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 3;
        gbc.weightx = 1.0;
        form.add(emailSecretField, gbc);
        gbc.gridwidth = 1;
        r++;

        emailSecretStatusLabel.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        emailSecretStatusLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(emailSecretStatusLabel, gbc);
        gbc.gridwidth = 1;

        JPanel actionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        emailLoginGoogleButton.addActionListener(e -> launchOneClickOAuthLogin(EmailConfig.Provider.GMAIL, false));
        emailLoginMicrosoftButton.addActionListener(e -> launchOneClickOAuthLogin(EmailConfig.Provider.MSGRAPH, false));
        emailTestButton.addActionListener(e -> testCurrentEmailConnection());
        actionRow.add(emailLoginGoogleButton);
        actionRow.add(emailLoginMicrosoftButton);
        actionRow.add(emailTestButton);

        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(actionRow, gbc);
        gbc.gridwidth = 1;

        // License-gated collapsible Enterprise OAuth App (BYOA) panel
        configureByoaToggle(emailByoaToggle, emailByoaFieldsPanel);
        buildByoaFieldsPanel(emailByoaFieldsPanel,
                bundle.getString("EmailClientId"), emailByoaClientIdField,
                bundle.getString("EmailTenantId"), emailByoaTenantIdField,
                bundle.getString("ByoaClientSecret"), emailByoaClientSecretField);
        buildByoaLicenseCallout(emailByoaCalloutPanel);

        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        gbc.fill = GridBagConstraints.NONE;
        form.add(emailByoaToggle, gbc);

        gbc.gridy = r++;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        form.add(emailByoaFieldsPanel, gbc);

        gbc.gridy = r;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        form.add(emailByoaCalloutPanel, gbc);
        gbc.gridwidth = 1;

        emailProviderCombo.addActionListener(e -> updateEmailProviderFieldStates());
        emailSmtpPortSpinner.addChangeListener(e -> {
            int p = ((Number) emailSmtpPortSpinner.getValue()).intValue();
            if (p == 465) {
                emailStartTlsCheck.setSelected(false);
            } else if (p == 587) {
                emailStartTlsCheck.setSelected(true);
            }
        });

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(form, BorderLayout.NORTH);
        pane.add(wrapper, BorderLayout.CENTER);
        refreshEmailAccountCombo(emailConfig.defaultAccount());
        return pane;
    }

    private static void addEmailRow(
            JPanel form,
            GridBagConstraints gbc,
            int row,
            String label1,
            JComponent comp1,
            String label2,
            JComponent comp2
    ) {
        gbc.gridy = row;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        form.add(new JLabel(label1), gbc);

        gbc.gridx = 1;
        gbc.weightx = 0.5;
        form.add(comp1, gbc);

        gbc.gridx = 2;
        gbc.weightx = 0.0;
        form.add(new JLabel(label2), gbc);

        gbc.gridx = 3;
        gbc.weightx = 0.5;
        form.add(comp2, gbc);
    }

    private static void addEmailSingleRow(
            JPanel form,
            GridBagConstraints gbc,
            int row,
            String label,
            JComponent comp
    ) {
        gbc.gridy = row;
        gbc.gridx = 0;
        gbc.weightx = 0.0;
        form.add(new JLabel(label), gbc);

        gbc.gridx = 1;
        gbc.gridwidth = 3;
        gbc.weightx = 1.0;
        form.add(comp, gbc);
        gbc.gridwidth = 1;
    }

    private void refreshEmailAccountCombo(String selectId) {
        suppressEmailComboEvents = true;
        try {
            emailAccountCombo.removeAllItems();
            for (EmailConfig.AccountSpec acc : emailConfig.accounts()) {
                emailAccountCombo.addItem(acc.emailAddress());
            }
            if (!emailConfig.accounts().isEmpty()) {
                String target = (selectId != null && !selectId.isBlank())
                        ? selectId
                        : emailConfig.accounts().getFirst().emailAddress();
                String resolved = emailConfig.findAccount(target)
                        .map(EmailConfig.AccountSpec::emailAddress)
                        .orElseGet(() -> emailConfig.accounts().getFirst().emailAddress());
                emailAccountCombo.setSelectedItem(resolved);
                loadEmailAccountForm(resolved);
            } else {
                currentEmailAccountId = "";
                clearEmailAccountForm();
            }
        } finally {
            suppressEmailComboEvents = false;
        }
    }

    private void clearEmailAccountForm() {
        emailAddressField.setText("");
        emailSenderNameField.setText("");
        emailDescriptionField.setText("");
        emailProviderCombo.setSelectedItem(EmailConfig.Provider.GMAIL);
        emailPollSpinner.setValue(60);
        emailFolderField.setText("INBOX");
        emailImapHostField.setText("imap.gmail.com");
        emailImapPortSpinner.setValue(993);
        emailSmtpHostField.setText("smtp.gmail.com");
        emailSmtpPortSpinner.setValue(465);
        emailStartTlsCheck.setSelected(false);
        emailDefaultCheck.setSelected(emailConfig.accounts().isEmpty());
        emailEnabledCheck.setSelected(true);
        emailSecretField.setText("");
        emailByoaClientIdField.setText("");
        emailByoaTenantIdField.setText("");
        emailByoaClientSecretField.setText("");
        setByoaExpanded(emailByoaToggle, emailByoaFieldsPanel, false);
        emailSecretStatusLabel.setText(formatSecretStatus(secrets, SharedSecrets.emailSecretId("default")));
        updateEmailProviderFieldStates();
    }

    private void loadEmailAccountForm(String accountId) {
        Optional<EmailConfig.AccountSpec> opt = emailConfig.findAccount(accountId);
        if (opt.isEmpty()) {
            clearEmailAccountForm();
            return;
        }
        EmailConfig.AccountSpec acc = opt.get();
        currentEmailAccountId = acc.emailAddress();
        emailAddressField.setText(acc.emailAddress());
        emailSenderNameField.setText(acc.senderName() != null ? acc.senderName() : "");
        emailDescriptionField.setText(acc.description() != null ? acc.description() : "");
        emailProviderCombo.setSelectedItem(acc.provider());
        emailPollSpinner.setValue(acc.pollIntervalSeconds());
        emailFolderField.setText(acc.folder());
        emailImapHostField.setText(acc.imapHost() != null ? acc.imapHost() : "");
        emailImapPortSpinner.setValue(acc.imapPort());
        emailSmtpHostField.setText(acc.smtpHost() != null ? acc.smtpHost() : "");
        emailSmtpPortSpinner.setValue(acc.smtpPort());
        emailStartTlsCheck.setSelected(acc.smtpStartTls());
        emailDefaultCheck.setSelected(acc.emailAddress().equalsIgnoreCase(emailConfig.defaultAccount()));
        emailEnabledCheck.setSelected(acc.enabled());

        String key = secretKey(acc.emailAddress());
        String secret = pendingEmailSecrets.getOrDefault(
                key,
                SharedSecrets.resolveEmailSecret(secrets, acc.emailAddress()).orElse("")
        );
        emailSecretField.setText(secret);
        emailByoaClientIdField.setText(acc.clientId() != null ? acc.clientId() : "");
        String loadedTenant = acc.tenantId() != null && !"common".equalsIgnoreCase(acc.tenantId()) ? acc.tenantId() : "";
        emailByoaTenantIdField.setText(loadedTenant);
        String clientSecret = pendingEmailClientSecrets.getOrDefault(
                key,
                SharedSecrets.resolveEmailClientSecret(secrets, acc.emailAddress()).orElse("")
        );
        emailByoaClientSecretField.setText(clientSecret);
        boolean hasByoa = OAuthClientVault.isByoaOverride(acc.provider(), acc.clientId(), acc.tenantId())
                || !clientSecret.isEmpty();
        setByoaExpanded(emailByoaToggle, emailByoaFieldsPanel, isCommercialEntitled() && hasByoa);
        emailSecretStatusLabel.setText(formatSecretStatus(secrets, SharedSecrets.emailSecretId(acc.emailAddress())));
        updateEmailProviderFieldStates();
    }

    private void updateEmailProviderFieldStates() {
        EmailConfig.Provider provider = (EmailConfig.Provider) emailProviderCombo.getSelectedItem();
        boolean isImap = provider == EmailConfig.Provider.IMAP;
        boolean isOAuth = provider == EmailConfig.Provider.GMAIL || provider == EmailConfig.Provider.MSGRAPH;
        boolean entitled = isCommercialEntitled();

        emailImapHostField.setEnabled(isImap);
        emailImapPortSpinner.setEnabled(isImap);
        emailSmtpHostField.setEnabled(isImap);
        emailSmtpPortSpinner.setEnabled(isImap);
        emailStartTlsCheck.setEnabled(isImap);

        emailByoaToggle.setVisible(isOAuth && entitled);
        emailByoaFieldsPanel.setVisible(isOAuth && entitled && emailByoaToggle.isSelected());
        emailByoaTenantIdField.setEnabled(provider == EmailConfig.Provider.MSGRAPH);
        emailByoaCalloutPanel.setVisible(isOAuth && !entitled);
    }

    private EmailConfig.AccountSpec buildSpecFromEmailForm() {
        String addr = emailAddressField.getText().trim();
        String email = !addr.isEmpty() ? addr : currentEmailAccountId;
        if (email.isEmpty()) {
            return null;
        }
        Optional<EmailConfig.AccountSpec> existing = emailConfig.findAccount(email);
        EmailConfig.Provider provider = (EmailConfig.Provider) emailProviderCombo.getSelectedItem();
        String senderName = emailSenderNameField.getText().trim();
        String description = emailDescriptionField.getText().trim();
        int pollSec = ((Number) emailPollSpinner.getValue()).intValue();
        String folder = emailFolderField.getText().trim();
        String clientId;
        String tenantId;
        if (isCommercialEntitled() && (provider == EmailConfig.Provider.GMAIL || provider == EmailConfig.Provider.MSGRAPH)) {
            String rawCid = emailByoaClientIdField.getText().trim();
            String rawTid = emailByoaTenantIdField.getText().trim();
            clientId = rawCid.isEmpty() ? null : rawCid;
            tenantId = provider == EmailConfig.Provider.MSGRAPH
                    ? (rawTid.isEmpty() ? "common" : rawTid)
                    : null;
        } else {
            clientId = existing.map(EmailConfig.AccountSpec::clientId).orElse(null);
            tenantId = existing.map(EmailConfig.AccountSpec::tenantId)
                    .orElse(provider == EmailConfig.Provider.MSGRAPH ? "common" : null);
        }
        String imapHost = emailImapHostField.getText().trim();
        int imapPort = ((Number) emailImapPortSpinner.getValue()).intValue();
        boolean imapSsl = imapPort != 143;
        String smtpHost = emailSmtpHostField.getText().trim();
        int smtpPort = ((Number) emailSmtpPortSpinner.getValue()).intValue();
        boolean startTls = smtpPort != 465 && (smtpPort == 587 || emailStartTlsCheck.isSelected());
        boolean enabled = emailEnabledCheck.isSelected();

        return new EmailConfig.AccountSpec(
                email,
                senderName.isEmpty() ? null : senderName,
                description.isEmpty() ? null : description,
                provider,
                enabled,
                pollSec,
                folder.isEmpty() ? "INBOX" : folder,
                provider == EmailConfig.Provider.GMAIL ? "label:INBOX category:primary" : null,
                clientId,
                tenantId,
                imapHost.isEmpty() ? null : imapHost,
                imapPort,
                imapSsl,
                smtpHost.isEmpty() ? null : smtpHost,
                smtpPort,
                startTls
        );
    }

    private void commitCurrentEmailAccountForm() {
        EmailConfig.AccountSpec spec = buildSpecFromEmailForm();
        if (spec == null) {
            return;
        }
        if (!currentEmailAccountId.isEmpty() && !currentEmailAccountId.equalsIgnoreCase(spec.emailAddress())) {
            emailConfig = emailConfig.withoutAccount(currentEmailAccountId);
            pendingEmailSecrets.remove(secretKey(currentEmailAccountId));
            pendingEmailClientSecrets.remove(secretKey(currentEmailAccountId));
        }
        emailConfig = emailConfig.withUpsertedAccount(spec);
        if (emailDefaultCheck.isSelected()) {
            emailConfig = new EmailConfig(spec.emailAddress(), emailConfig.accounts());
        }
        String secretVal = new String(emailSecretField.getPassword()).strip();
        pendingEmailSecrets.put(secretKey(spec.emailAddress()), secretVal);
        if (isCommercialEntitled()) {
            String byoaSec = new String(emailByoaClientSecretField.getPassword()).strip();
            pendingEmailClientSecrets.put(secretKey(spec.emailAddress()), byoaSec);
        }
        currentEmailAccountId = spec.emailAddress();
    }

    private void addNewEmailAccount() {
        commitCurrentEmailAccountForm();
        suppressEmailComboEvents = true;
        try {
            currentEmailAccountId = "";
            clearEmailAccountForm();
            emailAddressField.requestFocusInWindow();
        } finally {
            suppressEmailComboEvents = false;
        }
    }

    private void removeSelectedEmailAccount() {
        String id = !emailAddressField.getText().trim().isEmpty()
                ? emailAddressField.getText().trim()
                : currentEmailAccountId;
        if (id.isEmpty()) {
            return;
        }
        emailConfig = emailConfig.withoutAccount(id);
        pendingEmailSecrets.remove(secretKey(id));
        initialEmailSecrets.remove(secretKey(id));
        pendingEmailClientSecrets.remove(secretKey(id));
        initialEmailClientSecrets.remove(secretKey(id));
        SharedSecrets.deleteEmailSecret(secrets, id);
        SharedSecrets.deleteEmailClientSecret(secrets, id);
        refreshEmailAccountCombo(emailConfig.defaultAccount());
    }

    private void setOAuthLoginButtonsEnabled(boolean enabled) {
        emailLoginGoogleButton.setEnabled(enabled);
        emailLoginMicrosoftButton.setEnabled(enabled);
        calendarLoginGoogleButton.setEnabled(enabled);
        calendarLoginMicrosoftButton.setEnabled(enabled);
    }

    /**
     * Resolves an optional {@code login_hint} email address for one-click OAuth sign-in.
     *
     * <p>Only hints an email address explicitly typed for a new account or an existing
     * account that has no stored token yet. When viewing an already-authenticated account,
     * returns {@code null} so the browser account picker lets the user add another account.
     */
    static String resolveOAuthLoginHint(
            String currentAccountId,
            String typedAccountId,
            String currentSecret,
            boolean alreadyConfigured
    ) {
        String typed = typedAccountId == null ? "" : typedAccountId.trim();
        String current = currentAccountId == null ? "" : currentAccountId.trim();
        String secret = currentSecret == null ? "" : currentSecret.trim();
        if (current.isEmpty()) {
            return (typed.contains("@") && !alreadyConfigured) ? typed : null;
        }
        if (secret.isEmpty() && current.contains("@")) {
            return current;
        }
        return null;
    }

    private void launchOneClickOAuthLogin(EmailConfig.Provider provider, boolean fromCalendarTab) {
        // Commit edits to existing committed accounts, but do not prematurely persist an
        // unauthenticated "+ Add" draft into emailConfig/calendarConfig before OAuth completes.
        if (!currentEmailAccountId.isEmpty()) {
            commitCurrentEmailAccountForm();
        }
        if (!currentCalendarAccountId.isEmpty()) {
            commitCurrentCalendarAccountForm();
        }

        boolean isNewEmailDraft = !fromCalendarTab && currentEmailAccountId.isEmpty();
        String typedEmail = emailAddressField.getText().trim();
        String draftSenderName = isNewEmailDraft ? emailSenderNameField.getText().trim() : "";
        String draftDescription = isNewEmailDraft ? emailDescriptionField.getText().trim() : "";
        boolean draftDefault = isNewEmailDraft && emailDefaultCheck.isSelected();

        String loginHint;
        if (fromCalendarTab) {
            String typedCalId = calendarAccountIdField.getText().trim();
            String calSecret = new String(calendarSecretField.getPassword()).strip();
            if (calSecret.isEmpty() && !currentCalendarAccountId.isEmpty() && calendarUseEmailCheck.isSelected()) {
                calSecret = pendingEmailSecrets.getOrDefault(secretKey(currentCalendarAccountId), "").strip();
            }
            loginHint = resolveOAuthLoginHint(
                    currentCalendarAccountId,
                    typedCalId,
                    calSecret,
                    calendarConfig.findAccount(typedCalId).isPresent()
            );
        } else {
            String emailSecret = new String(emailSecretField.getPassword()).strip();
            loginHint = resolveOAuthLoginHint(
                    currentEmailAccountId,
                    typedEmail,
                    emailSecret,
                    emailConfig.findAccount(typedEmail).isPresent()
            );
        }

        String byoaClientId = null;
        String byoaClientSecret = null;
        String byoaTenantId = null;
        if (isCommercialEntitled()) {
            String cid = (fromCalendarTab ? calendarByoaClientIdField : emailByoaClientIdField).getText().trim();
            String sec = new String((fromCalendarTab ? calendarByoaClientSecretField : emailByoaClientSecretField).getPassword()).strip();
            String tid = (fromCalendarTab ? calendarByoaTenantIdField : emailByoaTenantIdField).getText().trim();
            if (!cid.isEmpty()) {
                byoaClientId = cid;
            }
            if (!sec.isEmpty()) {
                byoaClientSecret = sec;
            }
            if (provider == EmailConfig.Provider.MSGRAPH && !tid.isEmpty() && !"common".equalsIgnoreCase(tid)) {
                byoaTenantId = tid;
            }
        }
        final String effectiveByoaClientId = byoaClientId;
        final String effectiveByoaClientSecret = byoaClientSecret;
        final String effectiveByoaTenantId = byoaTenantId;

        setOAuthLoginButtonsEnabled(false);
        Thread.ofVirtual().name("studio-oneclick-oauth").start(() -> {
            try {
                OAuthFlow.OAuthLoginResult login;
                if (effectiveByoaClientId != null || effectiveByoaTenantId != null) {
                    login = provider == EmailConfig.Provider.GMAIL
                            ? EmailOAuthFlow.loginWithGoogle(
                                    loginHint, effectiveByoaClientId, effectiveByoaClientSecret, Duration.ofMinutes(3))
                            : EmailOAuthFlow.loginWithMicrosoft(
                                    loginHint, effectiveByoaClientId, effectiveByoaClientSecret, effectiveByoaTenantId, Duration.ofMinutes(3));
                } else {
                    login = provider == EmailConfig.Provider.GMAIL
                            ? EmailOAuthFlow.loginWithGoogle(loginHint, Duration.ofMinutes(3))
                            : EmailOAuthFlow.loginWithMicrosoft(loginHint, Duration.ofMinutes(3));
                }
                SwingUtilities.invokeLater(() -> {
                    OAuthFlow.ProvisionedAccounts provisioned = OAuthFlow.provisionAccounts(
                            login, emailConfig, calendarConfig, secrets);
                    EmailConfig nextEmailConfig = provisioned.emailConfig();
                    if (isNewEmailDraft && (typedEmail.isEmpty() || typedEmail.equalsIgnoreCase(login.emailAddress()))) {
                        EmailConfig.AccountSpec spec = provisioned.emailAccount();
                        String senderName = !draftSenderName.isEmpty() ? draftSenderName : spec.senderName();
                        String description = !draftDescription.isEmpty() ? draftDescription : spec.description();
                        if (!Objects.equals(senderName, spec.senderName())
                                || !Objects.equals(description, spec.description())) {
                            EmailConfig.AccountSpec updatedSpec = new EmailConfig.AccountSpec(
                                    spec.emailAddress(), senderName, description, spec.provider(),
                                    spec.enabled(), spec.pollIntervalSeconds(), spec.folder(), spec.query(),
                                    spec.clientId(), spec.tenantId(), spec.imapHost(), spec.imapPort(),
                                    spec.imapSsl(), spec.smtpHost(), spec.smtpPort(), spec.smtpStartTls());
                            nextEmailConfig = nextEmailConfig.withUpsertedAccount(updatedSpec);
                        }
                        if (draftDefault) {
                            nextEmailConfig = new EmailConfig(spec.emailAddress(), nextEmailConfig.accounts());
                        }
                    }
                    emailConfig = nextEmailConfig;
                    calendarConfig = provisioned.calendarConfig();
                    String normalizedKey = secretKey(login.emailAddress());
                    pendingEmailSecrets.put(normalizedKey, login.refreshToken());
                    if (login.customClientSecret() != null && !login.customClientSecret().isBlank()) {
                        pendingEmailClientSecrets.put(normalizedKey, login.customClientSecret());
                        initialEmailClientSecrets.put(normalizedKey, login.customClientSecret());
                    } else {
                        pendingEmailClientSecrets.remove(normalizedKey);
                        initialEmailClientSecrets.remove(normalizedKey);
                    }
                    // provisionAccounts always links the calendar account (useEmailAccount=true) and
                    // deletes any standalone calendarClientSecret; clear stale in-memory state too.
                    pendingCalendarClientSecrets.remove(normalizedKey);
                    initialCalendarClientSecrets.remove(normalizedKey);
                    Optional<String> persisted = SharedSecrets.resolveEmailSecret(secrets, login.emailAddress());
                    if (persisted.map(login.refreshToken()::equals).orElse(false)) {
                        initialEmailSecrets.put(normalizedKey, login.refreshToken());
                    } else {
                        logger.error("OAuth refresh token for '{}' was not persisted to SecretStore", login.emailAddress());
                        JOptionPane.showMessageDialog(
                                this,
                                MessageFormat.format(
                                        bundle.getString("SecretSaveError"),
                                        login.emailAddress(),
                                        "Could not save OAuth refresh token to credential store"),
                                bundle.getString("Title"),
                                JOptionPane.ERROR_MESSAGE);
                    }
                    refreshEmailAccountCombo(login.emailAddress());
                    refreshCalendarAccountCombo(login.emailAddress());
                    setOAuthLoginButtonsEnabled(true);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    setOAuthLoginButtonsEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("EmailTestFailure"), ex.getMessage()),
                            bundle.getString("Title"),
                            JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private void testCurrentEmailConnection() {
        commitCurrentEmailAccountForm();
        EmailConfig.AccountSpec spec = buildSpecFromEmailForm();
        if (spec == null) {
            return;
        }
        String secretVal = new String(emailSecretField.getPassword()).strip();
        emailTestButton.setEnabled(false);
        Thread.ofVirtual().name("studio-email-test").start(() -> {
            try {
                var client = EmailServices.createDefaultClient(
                        spec,
                        id -> secretVal.isEmpty()
                                ? SharedSecrets.resolveEmailSecret(secrets, id)
                                : Optional.of(secretVal)
                );
                String status = client.testConnection();
                SwingUtilities.invokeLater(() -> {
                    emailTestButton.setEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("EmailTestSuccess"), status),
                            bundle.getString("Title"),
                            JOptionPane.INFORMATION_MESSAGE);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    emailTestButton.setEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("EmailTestFailure"), ex.getMessage()),
                            bundle.getString("Title"),
                            JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private static String secretKey(String accountId) {
        return accountId == null ? "" : accountId.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Reconciles a pending account secret against the value loaded when the dialog
     * opened so saving Settings never deletes unloaded secrets or overwrites
     * refresh tokens rotated in the background.
     *
     * @param secrets the target secret store.
     * @param accountId the email or calendar account identifier.
     * @param pendingSecret the value currently in the form/pending map.
     * @param initialSecret the value originally loaded when the dialog opened.
     * @param email {@code true} for an email account secret; {@code false} for a standalone calendar secret.
     * @return {@code true} if no write was needed or the write succeeded; {@code false} if saving failed.
     */
    static boolean syncAccountSecret(
            SecretStore secrets,
            String accountId,
            String pendingSecret,
            String initialSecret,
            boolean email
    ) {
        String pending = pendingSecret == null ? "" : pendingSecret.strip();
        String initial = initialSecret == null ? "" : initialSecret.strip();
        if (pending.isEmpty()) {
            if (!initial.isEmpty()) {
                if (email) {
                    SharedSecrets.deleteEmailSecret(secrets, accountId);
                } else {
                    SharedSecrets.deleteCalendarSecret(secrets, accountId);
                }
            }
            return true;
        }
        Optional<String> currentlyStored = email
                ? SharedSecrets.resolveEmailSecret(secrets, accountId)
                : SharedSecrets.resolveCalendarSecret(secrets, accountId, false);
        if (pending.equals(initial) && currentlyStored.isPresent()) {
            return true;
        }
        return email
                ? SharedSecrets.saveEmailSecret(secrets, accountId, pending)
                : SharedSecrets.saveCalendarSecret(secrets, accountId, pending);
    }

    private void saveEmailConfiguration() {
        commitCurrentEmailAccountForm();
        emailConfig.save();
        for (EmailConfig.AccountSpec acc : emailConfig.accounts()) {
            String key = secretKey(acc.emailAddress());
            String sec = pendingEmailSecrets.getOrDefault(key, "");
            String initial = initialEmailSecrets.getOrDefault(key, "");
            if (!syncAccountSecret(secrets, acc.emailAddress(), sec, initial, true)) {
                logger.error("Failed to save email secret for '{}'", acc.emailAddress());
                JOptionPane.showMessageDialog(
                        this,
                        MessageFormat.format(
                                bundle.getString("SecretSaveError"),
                                acc.emailAddress(),
                                "Could not save credential to SecretStore"),
                        bundle.getString("Title"),
                        JOptionPane.ERROR_MESSAGE);
            }
            if (isCommercialEntitled()) {
                syncByoaClientSecret(
                        secrets,
                        acc.emailAddress(),
                        pendingEmailClientSecrets.getOrDefault(key, ""),
                        initialEmailClientSecrets.getOrDefault(key, ""),
                        true);
            }
        }
        EmailServices.getInstance().reload(emailConfig, secrets);
        if (HubManager.getInstance().isRunning()) {
            Thread.ofVirtual().name("hub-email-reload").start(() -> {
                try {
                    var overview = HubManager.getInstance().client().getOverview();
                    if (overview != null && overview.config() != null) {
                        HubManager.getInstance().client().saveConfig(overview.config());
                    }
                } catch (Exception ex) {
                    logger.debug("Could not notify Agent Hub after saving email config: {}", ex.getMessage());
                }
            });
        }
    }

    private JPanel createCalendarAccountsPane() {
        JPanel pane = new JPanel(new BorderLayout(6, 6));
        pane.setBorder(new EmptyBorder(8, 10, 8, 10));

        JPanel topBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        topBar.add(new JLabel(bundle.getString("CalendarAccount")));
        calendarAccountCombo.setPreferredSize(new Dimension(190, 26));
        calendarAccountCombo.addActionListener(e -> {
            if (!suppressCalendarComboEvents) {
                commitCurrentCalendarAccountForm();
                String selectedId = (String) calendarAccountCombo.getSelectedItem();
                if (selectedId != null) {
                    loadCalendarAccountForm(selectedId);
                }
            }
        });
        topBar.add(calendarAccountCombo);

        JButton addBtn = new JButton(bundle.getString("CalendarAdd"));
        addBtn.addActionListener(e -> addNewCalendarAccount());
        JButton removeBtn = new JButton(bundle.getString("CalendarRemove"));
        removeBtn.addActionListener(e -> removeSelectedCalendarAccount());
        topBar.add(addBtn);
        topBar.add(removeBtn);
        topBar.add(calendarDefaultCheck);
        topBar.add(calendarEnabledCheck);
        pane.add(topBar, BorderLayout.NORTH);

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;

        int r = 0;
        addEmailRow(form, gbc, r++,
                bundle.getString("CalendarAccountId"), calendarAccountIdField,
                bundle.getString("CalendarProvider"), calendarProviderCombo);
        addEmailRow(form, gbc, r++,
                bundle.getString("CalendarId"), calendarIdField,
                bundle.getString("CalendarPollInterval"), calendarPollSpinner);
        addEmailSingleRow(form, gbc, r++,
                bundle.getString("CalendarDescription"), calendarDescriptionField);

        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(calendarUseEmailCheck, gbc);
        gbc.gridwidth = 1;

        calendarSecretField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        gbc.gridx = 0;
        gbc.gridy = r;
        gbc.weightx = 0.0;
        form.add(new JLabel(bundle.getString("CalendarSecret")), gbc);
        gbc.gridx = 1;
        gbc.gridwidth = 3;
        gbc.weightx = 1.0;
        form.add(calendarSecretField, gbc);
        gbc.gridwidth = 1;
        r++;

        calendarSecretStatusLabel.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        calendarSecretStatusLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(calendarSecretStatusLabel, gbc);
        gbc.gridwidth = 1;

        JPanel actionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        calendarLoginGoogleButton.addActionListener(e -> launchOneClickOAuthLogin(EmailConfig.Provider.GMAIL, true));
        calendarLoginMicrosoftButton.addActionListener(e -> launchOneClickOAuthLogin(EmailConfig.Provider.MSGRAPH, true));
        calendarTestButton.addActionListener(e -> testCurrentCalendarConnection());
        actionRow.add(calendarLoginGoogleButton);
        actionRow.add(calendarLoginMicrosoftButton);
        actionRow.add(calendarTestButton);

        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(actionRow, gbc);
        gbc.gridwidth = 1;

        // License-gated collapsible Enterprise OAuth App (BYOA) panel
        configureByoaToggle(calendarByoaToggle, calendarByoaFieldsPanel);
        buildByoaFieldsPanel(calendarByoaFieldsPanel,
                bundle.getString("CalendarClientId"), calendarByoaClientIdField,
                bundle.getString("CalendarTenantId"), calendarByoaTenantIdField,
                bundle.getString("ByoaClientSecret"), calendarByoaClientSecretField);
        buildByoaLicenseCallout(calendarByoaCalloutPanel);

        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        gbc.fill = GridBagConstraints.NONE;
        form.add(calendarByoaToggle, gbc);

        gbc.gridy = r++;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        form.add(calendarByoaFieldsPanel, gbc);

        gbc.gridy = r;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        form.add(calendarByoaCalloutPanel, gbc);
        gbc.gridwidth = 1;

        calendarProviderCombo.addActionListener(e -> updateCalendarProviderFieldStates());
        calendarUseEmailCheck.addActionListener(e -> updateCalendarProviderFieldStates());

        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(form, BorderLayout.NORTH);
        pane.add(wrapper, BorderLayout.CENTER);
        refreshCalendarAccountCombo(calendarConfig.defaultAccount());
        return pane;
    }

    private void refreshCalendarAccountCombo(String selectId) {
        suppressCalendarComboEvents = true;
        try {
            calendarAccountCombo.removeAllItems();
            for (CalendarConfig.AccountSpec acc : calendarConfig.accounts()) {
                calendarAccountCombo.addItem(acc.accountId());
            }
            if (!calendarConfig.accounts().isEmpty()) {
                String target = (selectId != null && !selectId.isBlank())
                        ? selectId
                        : calendarConfig.accounts().getFirst().accountId();
                String resolved = calendarConfig.findAccount(target)
                        .map(CalendarConfig.AccountSpec::accountId)
                        .orElseGet(() -> calendarConfig.accounts().getFirst().accountId());
                calendarAccountCombo.setSelectedItem(resolved);
                loadCalendarAccountForm(resolved);
            } else {
                currentCalendarAccountId = "";
                clearCalendarAccountForm();
            }
        } finally {
            suppressCalendarComboEvents = false;
        }
    }

    private void clearCalendarAccountForm() {
        calendarAccountIdField.setText("");
        calendarProviderCombo.setSelectedItem(CalendarConfig.Provider.GOOGLE);
        calendarIdField.setText("primary");
        calendarDescriptionField.setText("");
        calendarPollSpinner.setValue(300);
        calendarUseEmailCheck.setSelected(true);
        calendarDefaultCheck.setSelected(calendarConfig.accounts().isEmpty());
        calendarEnabledCheck.setSelected(true);
        calendarSecretField.setText("");
        calendarByoaClientIdField.setText("");
        calendarByoaTenantIdField.setText("");
        calendarByoaClientSecretField.setText("");
        setByoaExpanded(calendarByoaToggle, calendarByoaFieldsPanel, false);
        calendarSecretStatusLabel.setText(formatSecretStatus(secrets, SharedSecrets.calendarSecretId("default")));
        updateCalendarProviderFieldStates();
    }

    private void loadCalendarAccountForm(String accountId) {
        Optional<CalendarConfig.AccountSpec> opt = calendarConfig.findAccount(accountId);
        if (opt.isEmpty()) {
            clearCalendarAccountForm();
            return;
        }
        CalendarConfig.AccountSpec acc = opt.get();
        currentCalendarAccountId = acc.accountId();
        calendarAccountIdField.setText(acc.accountId());
        calendarProviderCombo.setSelectedItem(acc.provider());
        calendarIdField.setText(acc.calendarId() != null ? acc.calendarId() : "primary");
        calendarDescriptionField.setText(acc.description() != null ? acc.description() : "");
        calendarPollSpinner.setValue(acc.pollIntervalSeconds());
        calendarUseEmailCheck.setSelected(acc.useEmailAccount());
        calendarDefaultCheck.setSelected(acc.accountId().equalsIgnoreCase(calendarConfig.defaultAccount()));
        calendarEnabledCheck.setSelected(acc.enabled());

        String key = secretKey(acc.accountId());
        String secret = pendingCalendarSecrets.getOrDefault(
                key,
                SharedSecrets.resolveCalendarSecret(secrets, acc.accountId(), false).orElse("")
        );
        calendarSecretField.setText(secret);
        calendarByoaClientIdField.setText(acc.clientId() != null ? acc.clientId() : "");
        String loadedTenant = acc.tenantId() != null && !"common".equalsIgnoreCase(acc.tenantId()) ? acc.tenantId() : "";
        calendarByoaTenantIdField.setText(loadedTenant);
        String clientSecret = pendingCalendarClientSecrets.getOrDefault(
                key,
                SharedSecrets.resolveCalendarClientSecret(secrets, acc.accountId(), false).orElse("")
        );
        calendarByoaClientSecretField.setText(clientSecret);
        EmailConfig.Provider mappedProvider = acc.provider() == CalendarConfig.Provider.GOOGLE
                ? EmailConfig.Provider.GMAIL
                : (acc.provider() == CalendarConfig.Provider.MSGRAPH ? EmailConfig.Provider.MSGRAPH : EmailConfig.Provider.IMAP);
        boolean hasByoa = (acc.provider() == CalendarConfig.Provider.GOOGLE || acc.provider() == CalendarConfig.Provider.MSGRAPH)
                && (OAuthClientVault.isByoaOverride(mappedProvider, acc.clientId(), acc.tenantId()) || !clientSecret.isEmpty());
        setByoaExpanded(calendarByoaToggle, calendarByoaFieldsPanel, isCommercialEntitled() && hasByoa);
        SecretId statusId = (secret.isEmpty() && acc.useEmailAccount() && emailConfig.findAccount(acc.accountId()).isPresent())
                ? SharedSecrets.emailSecretId(acc.accountId())
                : SharedSecrets.calendarSecretId(acc.accountId());
        calendarSecretStatusLabel.setText(formatSecretStatus(secrets, statusId));
        updateCalendarProviderFieldStates();
    }

    private void updateCalendarProviderFieldStates() {
        CalendarConfig.Provider provider = (CalendarConfig.Provider) calendarProviderCombo.getSelectedItem();
        boolean isOAuth = provider == CalendarConfig.Provider.GOOGLE || provider == CalendarConfig.Provider.MSGRAPH;
        boolean entitled = isCommercialEntitled();

        calendarUseEmailCheck.setEnabled(isOAuth);
        calendarSecretField.setEnabled(isOAuth);
        calendarByoaToggle.setVisible(isOAuth && entitled);
        calendarByoaFieldsPanel.setVisible(isOAuth && entitled && calendarByoaToggle.isSelected());
        calendarByoaTenantIdField.setEnabled(provider == CalendarConfig.Provider.MSGRAPH);
        calendarByoaCalloutPanel.setVisible(isOAuth && !entitled);
    }

    private CalendarConfig.AccountSpec buildSpecFromCalendarForm() {
        String idText = calendarAccountIdField.getText().trim();
        String accountId = !idText.isEmpty() ? idText : currentCalendarAccountId;
        if (accountId.isEmpty()) {
            return null;
        }
        Optional<CalendarConfig.AccountSpec> existing = calendarConfig.findAccount(accountId);
        CalendarConfig.Provider provider = (CalendarConfig.Provider) calendarProviderCombo.getSelectedItem();
        String calId = calendarIdField.getText().trim();
        String description = calendarDescriptionField.getText().trim();
        int pollSec = ((Number) calendarPollSpinner.getValue()).intValue();
        boolean useEmail = calendarUseEmailCheck.isSelected();
        String clientId;
        String tenantId;
        if (isCommercialEntitled()
                && (provider == CalendarConfig.Provider.GOOGLE || provider == CalendarConfig.Provider.MSGRAPH)) {
            String rawCid = calendarByoaClientIdField.getText().trim();
            String rawTid = calendarByoaTenantIdField.getText().trim();
            clientId = rawCid.isEmpty() ? null : rawCid;
            tenantId = provider == CalendarConfig.Provider.MSGRAPH
                    ? (rawTid.isEmpty() ? "common" : rawTid)
                    : null;
        } else {
            clientId = existing.map(CalendarConfig.AccountSpec::clientId).orElse(null);
            tenantId = existing.map(CalendarConfig.AccountSpec::tenantId)
                    .orElse(provider == CalendarConfig.Provider.MSGRAPH ? "common" : null);
        }
        boolean enabled = calendarEnabledCheck.isSelected();

        return new CalendarConfig.AccountSpec(
                accountId,
                description.isEmpty() ? null : description,
                provider,
                enabled,
                pollSec,
                calId.isEmpty() ? "primary" : calId,
                useEmail,
                clientId,
                tenantId
        );
    }

    private void commitCurrentCalendarAccountForm() {
        CalendarConfig.AccountSpec spec = buildSpecFromCalendarForm();
        if (spec == null) {
            return;
        }
        if (!currentCalendarAccountId.isEmpty() && !currentCalendarAccountId.equalsIgnoreCase(spec.accountId())) {
            calendarConfig = calendarConfig.withoutAccount(currentCalendarAccountId);
            pendingCalendarSecrets.remove(secretKey(currentCalendarAccountId));
            pendingCalendarClientSecrets.remove(secretKey(currentCalendarAccountId));
        }
        calendarConfig = calendarConfig.withUpsertedAccount(spec);
        if (calendarDefaultCheck.isSelected()) {
            calendarConfig = new CalendarConfig(spec.accountId(), calendarConfig.accounts());
        }
        String secretVal = new String(calendarSecretField.getPassword()).strip();
        pendingCalendarSecrets.put(secretKey(spec.accountId()), secretVal);
        if (isCommercialEntitled()) {
            String byoaSec = new String(calendarByoaClientSecretField.getPassword()).strip();
            pendingCalendarClientSecrets.put(secretKey(spec.accountId()), byoaSec);
        }
        currentCalendarAccountId = spec.accountId();
    }

    private void addNewCalendarAccount() {
        commitCurrentCalendarAccountForm();
        suppressCalendarComboEvents = true;
        try {
            currentCalendarAccountId = "";
            clearCalendarAccountForm();
            calendarAccountIdField.requestFocusInWindow();
        } finally {
            suppressCalendarComboEvents = false;
        }
    }

    private void removeSelectedCalendarAccount() {
        String id = !calendarAccountIdField.getText().trim().isEmpty()
                ? calendarAccountIdField.getText().trim()
                : currentCalendarAccountId;
        if (id.isEmpty()) {
            return;
        }
        calendarConfig = calendarConfig.withoutAccount(id);
        pendingCalendarSecrets.remove(secretKey(id));
        initialCalendarSecrets.remove(secretKey(id));
        pendingCalendarClientSecrets.remove(secretKey(id));
        initialCalendarClientSecrets.remove(secretKey(id));
        SharedSecrets.deleteCalendarSecret(secrets, id);
        SharedSecrets.deleteCalendarClientSecret(secrets, id);
        refreshCalendarAccountCombo(calendarConfig.defaultAccount());
    }

    private void testCurrentCalendarConnection() {
        commitCurrentEmailAccountForm();
        commitCurrentCalendarAccountForm();
        CalendarConfig.AccountSpec spec = buildSpecFromCalendarForm();
        if (spec == null) {
            return;
        }
        String secretVal = new String(calendarSecretField.getPassword()).strip();
        calendarTestButton.setEnabled(false);
        Thread.ofVirtual().name("studio-calendar-test").start(() -> {
            try {
                CalendarServices testServices = new CalendarServices();
                testServices.setEmailConfigSupplier(() -> emailConfig);
                var client = testServices.createDefaultClient(
                        spec,
                        s -> !secretVal.isEmpty()
                                ? Optional.of(secretVal)
                                : SharedSecrets.resolveCalendarSecret(secrets, s.accountId(), s.useEmailAccount())
                );
                String status = client.testConnection();
                SwingUtilities.invokeLater(() -> {
                    calendarTestButton.setEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("CalendarTestSuccess"), status),
                            bundle.getString("Title"),
                            JOptionPane.INFORMATION_MESSAGE);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    calendarTestButton.setEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("CalendarTestFailure"), ex.getMessage()),
                            bundle.getString("Title"),
                            JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private void saveCalendarConfiguration() {
        commitCurrentCalendarAccountForm();
        calendarConfig.save();
        for (CalendarConfig.AccountSpec acc : calendarConfig.accounts()) {
            String key = secretKey(acc.accountId());
            String sec = pendingCalendarSecrets.getOrDefault(key, "");
            String initial = initialCalendarSecrets.getOrDefault(key, "");
            if (!syncAccountSecret(secrets, acc.accountId(), sec, initial, false)) {
                logger.error("Failed to save calendar secret for '{}'", acc.accountId());
                JOptionPane.showMessageDialog(
                        this,
                        MessageFormat.format(
                                bundle.getString("SecretSaveError"),
                                acc.accountId(),
                                "Could not save credential to SecretStore"),
                        bundle.getString("Title"),
                        JOptionPane.ERROR_MESSAGE);
            }
            if (isCommercialEntitled()) {
                syncByoaClientSecret(
                        secrets,
                        acc.accountId(),
                        pendingCalendarClientSecrets.getOrDefault(key, ""),
                        initialCalendarClientSecrets.getOrDefault(key, ""),
                        false);
            }
        }
        CalendarServices.getInstance().reload(calendarConfig, secrets);
    }

    // ---- BYOA Disclosure Helpers ----

    private void configureByoaToggle(JToggleButton toggle, JPanel fieldsPanel) {
        toggle.setBorderPainted(false);
        toggle.setContentAreaFilled(false);
        toggle.setFocusPainted(false);
        toggle.setHorizontalAlignment(SwingConstants.LEFT);
        toggle.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        toggle.addActionListener(e -> {
            setByoaExpanded(toggle, fieldsPanel, toggle.isSelected());
            pack();
        });
    }

    private void setByoaExpanded(JToggleButton toggle, JPanel fieldsPanel, boolean expanded) {
        toggle.setSelected(expanded);
        toggle.setText(bundle.getString(expanded ? "ByoaToggleExpanded" : "ByoaToggleCollapsed"));
        fieldsPanel.setVisible(expanded && toggle.isVisible());
    }

    private static void buildByoaFieldsPanel(
            JPanel panel,
            String clientIdLabel,
            JTextField clientIdField,
            String tenantIdLabel,
            JTextField tenantIdField,
            String clientSecretLabel,
            JPasswordField clientSecretField
    ) {
        panel.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, UIManager.getColor("Separator.foreground")),
                new EmptyBorder(6, 6, 4, 6)));
        clientSecretField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 4, 3, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        addEmailRow(panel, gbc, 0, clientIdLabel, clientIdField, tenantIdLabel, tenantIdField);
        addEmailSingleRow(panel, gbc, 1, clientSecretLabel, clientSecretField);
    }

    private void buildByoaLicenseCallout(JPanel panel) {
        JLabel callout = new JLabel(bundle.getString("ByoaLicenseCallout"));
        callout.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        callout.setForeground(UIManager.getColor("Label.disabledForeground"));
        JButton activateLink = new JButton(bundle.getString("SsoActivateLicense"));
        activateLink.putClientProperty(FlatClientProperties.BUTTON_TYPE, FlatClientProperties.BUTTON_TYPE_BORDERLESS);
        activateLink.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        activateLink.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        activateLink.addActionListener(e -> openLicenseDialogAndRefresh());
        panel.add(callout);
        panel.add(activateLink);
    }

    private static void syncByoaClientSecret(
            SecretStore secrets,
            String accountId,
            String pendingSecret,
            String initialSecret,
            boolean email
    ) {
        if (secrets == null || accountId == null || accountId.isBlank()) {
            return;
        }
        String pending = pendingSecret == null ? "" : pendingSecret.strip();
        String initial = initialSecret == null ? "" : initialSecret.strip();
        if (pending.isEmpty()) {
            if (!initial.isEmpty()) {
                if (email) {
                    SharedSecrets.deleteEmailClientSecret(secrets, accountId);
                } else {
                    SharedSecrets.deleteCalendarClientSecret(secrets, accountId);
                }
            }
            return;
        }
        if (pending.equals(initial)) {
            return;
        }
        if (email) {
            SharedSecrets.saveEmailClientSecret(secrets, accountId, pending);
        } else {
            SharedSecrets.saveCalendarClientSecret(secrets, accountId, pending);
        }
    }

    // ---- Enterprise SSO Tab ----

    private JPanel createEnterpriseSsoPane() {
        // Card 1: Locked upgrade panel (unlicensed)
        JPanel lockedCard = new JPanel(new GridBagLayout());
        lockedCard.setBorder(new EmptyBorder(24, 24, 24, 24));
        JPanel lockedInner = new JPanel();
        lockedInner.setLayout(new BoxLayout(lockedInner, BoxLayout.Y_AXIS));
        JLabel lockedTitle = new JLabel(bundle.getString("SsoLockedTitle"));
        lockedTitle.putClientProperty(FlatClientProperties.STYLE_CLASS, "h3");
        lockedTitle.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextArea lockedBody = new JTextArea(bundle.getString("SsoLockedBody"));
        lockedBody.setEditable(false);
        lockedBody.setFocusable(false);
        lockedBody.setOpaque(false);
        lockedBody.setLineWrap(true);
        lockedBody.setWrapStyleWord(true);
        lockedBody.setColumns(44);
        lockedBody.setAlignmentX(Component.LEFT_ALIGNMENT);
        JButton activateBtn = new JButton(bundle.getString("SsoActivateLicense"));
        activateBtn.setAlignmentX(Component.LEFT_ALIGNMENT);
        activateBtn.addActionListener(e -> openLicenseDialogAndRefresh());
        lockedInner.add(lockedTitle);
        lockedInner.add(Box.createVerticalStrut(8));
        lockedInner.add(lockedBody);
        lockedInner.add(Box.createVerticalStrut(14));
        lockedInner.add(activateBtn);
        lockedCard.add(lockedInner);

        // Card 2: Full Enterprise SSO Profile Editor (licensed)
        JPanel editorCard = new JPanel(new BorderLayout(6, 6));
        editorCard.setBorder(new EmptyBorder(8, 10, 8, 10));

        JPanel topBar = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        topBar.add(new JLabel(bundle.getString("SsoProfile")));
        ssoProfileCombo.setPreferredSize(new Dimension(190, 26));
        ssoProfileCombo.addActionListener(e -> {
            if (!suppressSsoComboEvents) {
                commitCurrentSsoProfileForm();
                String selected = (String) ssoProfileCombo.getSelectedItem();
                if (selected != null) {
                    loadSsoProfileForm(selected);
                }
            }
        });
        topBar.add(ssoProfileCombo);

        JButton addSsoBtn = new JButton(bundle.getString("SsoAdd"));
        addSsoBtn.addActionListener(e -> addNewSsoProfile());
        JButton removeSsoBtn = new JButton(bundle.getString("SsoRemove"));
        removeSsoBtn.addActionListener(e -> removeSelectedSsoProfile());
        topBar.add(addSsoBtn);
        topBar.add(removeSsoBtn);
        topBar.add(ssoDefaultCheck);
        editorCard.add(topBar, BorderLayout.NORTH);

        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 4, 4, 4);
        gbc.anchor = GridBagConstraints.WEST;
        gbc.fill = GridBagConstraints.HORIZONTAL;

        int r = 0;
        addEmailRow(form, gbc, r++,
                bundle.getString("SsoProfileId"), ssoProfileIdField,
                bundle.getString("SsoDisplayName"), ssoDisplayNameField);
        addEmailSingleRow(form, gbc, r++, bundle.getString("SsoIssuer"), ssoIssuerField);
        addEmailRow(form, gbc, r++,
                bundle.getString("SsoClientId"), ssoClientIdField,
                bundle.getString("SsoAuthMode"), ssoAuthModeCombo);
        addEmailRow(form, gbc, r++,
                bundle.getString("SsoTokenType"), ssoTokenTypeCombo,
                bundle.getString("SsoAudience"), ssoAudienceField);
        addEmailSingleRow(form, gbc, r++, bundle.getString("SsoResource"), ssoResourceField);
        addEmailSingleRow(form, gbc, r++, bundle.getString("SsoScopes"), ssoScopesField);

        ssoClientSecretField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        addEmailSingleRow(form, gbc, r++, bundle.getString("SsoClientSecret"), ssoClientSecretField);

        JPanel trustRow = new JPanel(new BorderLayout(6, 0));
        trustRow.add(ssoTruststorePathField, BorderLayout.CENTER);
        JButton browseTrustBtn = new JButton(bundle.getString("SsoBrowse"));
        browseTrustBtn.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser(ssoTruststorePathField.getText().trim());
            chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
            if (chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION
                    && chooser.getSelectedFile() != null) {
                ssoTruststorePathField.setText(chooser.getSelectedFile().getPath());
            }
        });
        trustRow.add(browseTrustBtn, BorderLayout.EAST);
        ssoTruststorePasswordField.putClientProperty(FlatClientProperties.STYLE, "showRevealButton: true");
        addEmailRow(form, gbc, r++,
                bundle.getString("SsoTruststorePath"), trustRow,
                bundle.getString("SsoTruststorePassword"), ssoTruststorePasswordField);

        ssoSessionStatusLabel.putClientProperty(FlatClientProperties.STYLE_CLASS, "small");
        ssoSessionStatusLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        gbc.gridx = 1;
        gbc.gridy = r++;
        gbc.gridwidth = 3;
        form.add(ssoSessionStatusLabel, gbc);
        gbc.gridwidth = 1;

        JPanel actionRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        ssoTestDiscoveryButton.addActionListener(e -> testCurrentSsoDiscovery());
        ssoSignInButton.addActionListener(e -> signInCurrentSsoProfile());
        ssoSignOutButton.addActionListener(e -> signOutCurrentSsoProfile());
        actionRow.add(ssoTestDiscoveryButton);
        actionRow.add(ssoSignInButton);
        actionRow.add(ssoSignOutButton);
        gbc.gridx = 1;
        gbc.gridy = r;
        gbc.gridwidth = 3;
        form.add(actionRow, gbc);
        gbc.gridwidth = 1;

        JPanel editorWrapper = new JPanel(new BorderLayout());
        editorWrapper.add(form, BorderLayout.NORTH);
        editorCard.add(editorWrapper, BorderLayout.CENTER);

        this.ssoLockedCard = lockedCard;
        this.ssoEditorCard = editorCard;
        ssoTabCardHolder.add(lockedCard, "locked");
        ssoTabCardHolder.add(editorCard, "editor");
        refreshSsoProfileCombo(ssoConfig.defaultProfile());
        return ssoTabCardHolder;
    }

    private String[] ssoProfileIds() {
        List<String> ids = new ArrayList<>();
        ids.add("");
        for (SsoConfig.OidcProfile p : ssoConfig.profiles()) {
            ids.add(p.id());
        }
        return ids.toArray(String[]::new);
    }

    private String defaultSsoProfileId() {
        return ssoConfig.defaultProfile() != null ? ssoConfig.defaultProfile() : "";
    }

    private void refreshSsoProfileSelectors() {
        String[] ids = ssoProfileIds();
        String llmCur = comboText(llmSsoProfileCombo);
        String hubCur = comboText(hubSsoProfileCombo);
        setComboOptionsAndValue(llmSsoProfileCombo, ids, llmCur.isEmpty() ? defaultSsoProfileId() : llmCur);
        setComboOptionsAndValue(hubSsoProfileCombo, ids, hubCur.isEmpty() ? defaultSsoProfileId() : hubCur);
    }

    private void refreshSsoProfileCombo(String selectId) {
        suppressSsoComboEvents = true;
        try {
            ssoProfileCombo.removeAllItems();
            for (SsoConfig.OidcProfile p : ssoConfig.profiles()) {
                ssoProfileCombo.addItem(p.id());
            }
            if (!ssoConfig.profiles().isEmpty()) {
                String target = (selectId != null && !selectId.isBlank())
                        ? selectId
                        : ssoConfig.profiles().getFirst().id();
                String resolved = ssoConfig.findProfile(target)
                        .map(SsoConfig.OidcProfile::id)
                        .orElseGet(() -> ssoConfig.profiles().getFirst().id());
                ssoProfileCombo.setSelectedItem(resolved);
                loadSsoProfileForm(resolved);
            } else {
                currentSsoProfileId = "";
                clearSsoProfileForm();
            }
            refreshSsoProfileSelectors();
        } finally {
            suppressSsoComboEvents = false;
        }
    }

    private void clearSsoProfileForm() {
        ssoProfileIdField.setText("");
        ssoDisplayNameField.setText("");
        ssoIssuerField.setText("");
        ssoClientIdField.setText("");
        ssoAuthModeCombo.setSelectedItem(SsoConfig.AuthMode.INTERACTIVE_PKCE);
        ssoTokenTypeCombo.setSelectedItem(SsoConfig.TokenType.ACCESS_TOKEN);
        ssoScopesField.setText(SsoConfig.DEFAULT_SCOPES);
        ssoAudienceField.setText("");
        ssoResourceField.setText("");
        ssoClientSecretField.setText("");
        ssoTruststorePathField.setText("");
        ssoTruststorePasswordField.setText("");
        ssoDefaultCheck.setSelected(ssoConfig.profiles().isEmpty());
        ssoSessionStatusLabel.setText(bundle.getString("SsoStatusNotSignedIn"));
    }

    private void loadSsoProfileForm(String profileId) {
        Optional<SsoConfig.OidcProfile> opt = ssoConfig.findProfile(profileId);
        if (opt.isEmpty()) {
            clearSsoProfileForm();
            return;
        }
        SsoConfig.OidcProfile p = opt.get();
        currentSsoProfileId = p.id();
        ssoProfileIdField.setText(p.id());
        ssoDisplayNameField.setText(p.displayName() != null ? p.displayName() : "");
        ssoIssuerField.setText(p.issuer() != null ? p.issuer() : "");
        ssoClientIdField.setText(p.clientId() != null ? p.clientId() : "");
        ssoAuthModeCombo.setSelectedItem(p.authMode());
        ssoTokenTypeCombo.setSelectedItem(p.tokenType());
        ssoScopesField.setText(p.scopes() != null ? p.scopes() : SsoConfig.DEFAULT_SCOPES);
        ssoAudienceField.setText(p.audience() != null ? p.audience() : "");
        ssoResourceField.setText(p.resource() != null ? p.resource() : "");
        ssoTruststorePathField.setText(p.truststorePath() != null ? p.truststorePath() : "");
        ssoDefaultCheck.setSelected(p.id().equalsIgnoreCase(ssoConfig.defaultProfile()));

        String key = secretKey(p.id());
        ssoClientSecretField.setText(pendingSsoClientSecrets.getOrDefault(
                key, SharedSecrets.resolveSsoClientSecret(secrets, p.id()).orElse("")));
        ssoTruststorePasswordField.setText(pendingSsoTruststorePasswords.getOrDefault(
                key, SharedSecrets.resolveSsoTruststorePassword(secrets, p.id()).orElse("")));
        updateSsoSessionStatusLabel(p.id());
    }

    private void updateSsoSessionStatusLabel(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            ssoSessionStatusLabel.setText(bundle.getString("SsoStatusNotSignedIn"));
            return;
        }
        Optional<OidcSession> session = SharedSecrets.resolveSsoSession(secrets, profileId)
                .flatMap(OidcSession::fromJson);
        if (session.isPresent()) {
            OidcSession s = session.get();
            String who = (s.email() != null && !s.email().isBlank()) ? s.email() : s.subject();
            ssoSessionStatusLabel.setText(MessageFormat.format(bundle.getString("SsoStatusSignedIn"), who));
        } else {
            ssoSessionStatusLabel.setText(bundle.getString("SsoStatusNotSignedIn"));
        }
    }

    private SsoConfig.OidcProfile buildSpecFromSsoForm() {
        String idText = ssoProfileIdField.getText().trim();
        String id = !idText.isEmpty() ? idText : currentSsoProfileId;
        if (id.isEmpty()) {
            return null;
        }
        Optional<SsoConfig.OidcProfile> existing = ssoConfig.findProfile(id);
        String displayName = ssoDisplayNameField.getText().trim();
        String issuer = ssoIssuerField.getText().trim();
        String clientId = ssoClientIdField.getText().trim();
        SsoConfig.AuthMode authMode = (SsoConfig.AuthMode) ssoAuthModeCombo.getSelectedItem();
        SsoConfig.TokenType tokenType = (SsoConfig.TokenType) ssoTokenTypeCombo.getSelectedItem();
        String scopes = ssoScopesField.getText().trim();
        String audience = ssoAudienceField.getText().trim();
        String resource = ssoResourceField.getText().trim();
        String truststorePath = ssoTruststorePathField.getText().trim();

        return new SsoConfig.OidcProfile(
                id,
                displayName.isEmpty() ? id : displayName,
                issuer.isEmpty() ? null : issuer,
                clientId.isEmpty() ? null : clientId,
                scopes.isEmpty() ? SsoConfig.DEFAULT_SCOPES : scopes,
                audience.isEmpty() ? null : audience,
                resource.isEmpty() ? null : resource,
                authMode != null ? authMode : SsoConfig.AuthMode.INTERACTIVE_PKCE,
                tokenType != null ? tokenType : SsoConfig.TokenType.ACCESS_TOKEN,
                existing.map(SsoConfig.OidcProfile::redirectHost).orElse(SsoConfig.DEFAULT_REDIRECT_HOST),
                existing.map(SsoConfig.OidcProfile::redirectPort).orElse(0),
                existing.map(SsoConfig.OidcProfile::redirectPath).orElse(SsoConfig.DEFAULT_REDIRECT_PATH),
                truststorePath.isEmpty() ? null : truststorePath,
                existing.map(SsoConfig.OidcProfile::allowInsecureHttp).orElse(false),
                existing.map(SsoConfig.OidcProfile::authorizationEndpoint).orElse(null),
                existing.map(SsoConfig.OidcProfile::tokenEndpoint).orElse(null),
                existing.map(SsoConfig.OidcProfile::userinfoEndpoint).orElse(null),
                existing.map(SsoConfig.OidcProfile::jwksUri).orElse(null),
                existing.map(SsoConfig.OidcProfile::endSessionEndpoint).orElse(null),
                existing.map(SsoConfig.OidcProfile::deviceAuthorizationEndpoint).orElse(null),
                existing.map(SsoConfig.OidcProfile::extraAuthParams).orElse(Map.of())
        );
    }

    private void commitCurrentSsoProfileForm() {
        if (!isCommercialEntitled()) {
            return;
        }
        SsoConfig.OidcProfile spec = buildSpecFromSsoForm();
        if (spec == null) {
            return;
        }
        if (!currentSsoProfileId.isEmpty() && !currentSsoProfileId.equalsIgnoreCase(spec.id())) {
            ssoConfig = ssoConfig.withoutProfile(currentSsoProfileId);
            pendingSsoClientSecrets.remove(secretKey(currentSsoProfileId));
            pendingSsoTruststorePasswords.remove(secretKey(currentSsoProfileId));
        }
        ssoConfig = ssoConfig.withUpsertedProfile(spec);
        if (ssoDefaultCheck.isSelected()) {
            ssoConfig = ssoConfig.withDefaultProfile(spec.id());
        }
        String key = secretKey(spec.id());
        pendingSsoClientSecrets.put(key, new String(ssoClientSecretField.getPassword()).strip());
        pendingSsoTruststorePasswords.put(key, new String(ssoTruststorePasswordField.getPassword()).strip());
        currentSsoProfileId = spec.id();
        refreshSsoProfileSelectors();
    }

    private void addNewSsoProfile() {
        commitCurrentSsoProfileForm();
        suppressSsoComboEvents = true;
        try {
            currentSsoProfileId = "";
            clearSsoProfileForm();
            ssoProfileIdField.requestFocusInWindow();
        } finally {
            suppressSsoComboEvents = false;
        }
    }

    private void removeSelectedSsoProfile() {
        String id = !ssoProfileIdField.getText().trim().isEmpty()
                ? ssoProfileIdField.getText().trim()
                : currentSsoProfileId;
        if (id.isEmpty()) {
            return;
        }
        ssoConfig = ssoConfig.withoutProfile(id);
        String key = secretKey(id);
        pendingSsoClientSecrets.remove(key);
        initialSsoClientSecrets.remove(key);
        pendingSsoTruststorePasswords.remove(key);
        initialSsoTruststorePasswords.remove(key);
        SharedSecrets.deleteSsoClientSecret(secrets, id);
        SharedSecrets.deleteSsoTruststorePassword(secrets, id);
        OidcTokenManager.getInstance().signOut(id);
        refreshSsoProfileCombo(ssoConfig.defaultProfile());
    }

    private void testCurrentSsoDiscovery() {
        commitCurrentSsoProfileForm();
        SsoConfig.OidcProfile profile = buildSpecFromSsoForm();
        if (profile == null || profile.issuer() == null) {
            return;
        }
        String trustPwd = new String(ssoTruststorePasswordField.getPassword()).strip();
        ssoTestDiscoveryButton.setEnabled(false);
        Thread.ofVirtual().name("studio-sso-discovery").start(() -> {
            try {
                TlsContext tls = profile.truststorePath() != null
                        ? OidcTlsSupport.buildMergedTls(Path.of(profile.truststorePath()), trustPwd.isEmpty() ? null : trustPwd)
                        : null;
                try (HttpClient http = OidcTlsSupport.newHttpClientBuilder(tls).build()) {
                    OidcDiscovery.Metadata meta = new OidcDiscovery().resolve(profile, http);
                    SwingUtilities.invokeLater(() -> {
                        ssoTestDiscoveryButton.setEnabled(true);
                        JOptionPane.showMessageDialog(
                                this,
                                MessageFormat.format(bundle.getString("SsoDiscoverySuccess"), meta.issuer()),
                                bundle.getString("Title"),
                                JOptionPane.INFORMATION_MESSAGE);
                    });
                }
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    ssoTestDiscoveryButton.setEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("SsoDiscoveryFailure"), ex.getMessage()),
                            bundle.getString("Title"),
                            JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private void signInCurrentSsoProfile() {
        commitCurrentSsoProfileForm();
        SsoConfig.OidcProfile profile = buildSpecFromSsoForm();
        if (profile == null) {
            return;
        }
        String clientSecret = new String(ssoClientSecretField.getPassword()).strip();
        String trustPwd = new String(ssoTruststorePasswordField.getPassword()).strip();
        ssoSignInButton.setEnabled(false);
        Thread.ofVirtual().name("studio-sso-signin").start(() -> {
            try {
                TlsContext tls = profile.truststorePath() != null
                        ? OidcTlsSupport.buildMergedTls(
                                Path.of(profile.truststorePath()),
                                trustPwd.isEmpty() ? null : trustPwd)
                        : null;
                OidcDiscovery discovery = new OidcDiscovery();
                OidcSession session;
                try (HttpClient http = OidcTlsSupport.newHttpClientBuilder(tls).build()) {
                    session = switch (profile.authMode()) {
                        case CLIENT_CREDENTIALS -> EnterpriseOidcFlow.acquireClientCredentials(
                                profile, clientSecret.isEmpty() ? null : clientSecret,
                                profile.resource(), profile.scopes(), discovery, http);
                        case DEVICE_CODE -> EnterpriseOidcFlow.loginDeviceCode(
                                profile,
                                clientSecret.isEmpty() ? null : clientSecret,
                                discovery,
                                http,
                                prompt -> SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(
                                        this,
                                        "Open " + prompt.verificationUri() + "\nEnter code: " + prompt.userCode(),
                                        bundle.getString("TabEnterpriseSso"),
                                        JOptionPane.INFORMATION_MESSAGE)),
                                Duration.ofMinutes(3));
                        default -> EnterpriseOidcFlow.loginPkce(
                                profile, clientSecret.isEmpty() ? null : clientSecret,
                                discovery, http, null, Duration.ofMinutes(3));
                    };
                }
                OidcTokenManager.getInstance().saveSession(session);
                String who = (session.email() != null && !session.email().isBlank())
                        ? session.email() : session.subject();
                SwingUtilities.invokeLater(() -> {
                    ssoSignInButton.setEnabled(true);
                    updateSsoSessionStatusLabel(profile.id());
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("SsoSignInSuccess"), who),
                            bundle.getString("Title"),
                            JOptionPane.INFORMATION_MESSAGE);
                });
            } catch (Exception ex) {
                SwingUtilities.invokeLater(() -> {
                    ssoSignInButton.setEnabled(true);
                    JOptionPane.showMessageDialog(
                            this,
                            MessageFormat.format(bundle.getString("SsoSignInFailure"), ex.getMessage()),
                            bundle.getString("Title"),
                            JOptionPane.ERROR_MESSAGE);
                });
            }
        });
    }

    private void signOutCurrentSsoProfile() {
        String id = !ssoProfileIdField.getText().trim().isEmpty()
                ? ssoProfileIdField.getText().trim()
                : currentSsoProfileId;
        if (id.isEmpty()) {
            return;
        }
        OidcTokenManager.getInstance().signOut(id);
        updateSsoSessionStatusLabel(id);
        JOptionPane.showMessageDialog(
                this,
                MessageFormat.format(bundle.getString("SsoSignedOut"), id),
                bundle.getString("Title"),
                JOptionPane.INFORMATION_MESSAGE);
    }

    private void saveSsoConfiguration() {
        if (!isCommercialEntitled()) {
            return;
        }
        commitCurrentSsoProfileForm();
        ssoConfig.save();
        for (SsoConfig.OidcProfile p : ssoConfig.profiles()) {
            String key = secretKey(p.id());
            String clientSecret = pendingSsoClientSecrets.getOrDefault(key, "").strip();
            String initClientSecret = initialSsoClientSecrets.getOrDefault(key, "").strip();
            if (clientSecret.isEmpty()) {
                if (!initClientSecret.isEmpty()) {
                    SharedSecrets.deleteSsoClientSecret(secrets, p.id());
                }
            } else if (!clientSecret.equals(initClientSecret)) {
                SharedSecrets.saveSsoClientSecret(secrets, p.id(), clientSecret);
            }

            String trustPwd = pendingSsoTruststorePasswords.getOrDefault(key, "").strip();
            String initTrustPwd = initialSsoTruststorePasswords.getOrDefault(key, "").strip();
            if (trustPwd.isEmpty()) {
                if (!initTrustPwd.isEmpty()) {
                    SharedSecrets.deleteSsoTruststorePassword(secrets, p.id());
                }
            } else if (!trustPwd.equals(initTrustPwd)) {
                SharedSecrets.saveSsoTruststorePassword(secrets, p.id(), trustPwd);
            }
        }
        OidcTokenManager.getInstance().reload(ssoConfig, secrets);
    }

    // ---- Package-private test inspection hooks ----

    boolean isSsoEditorUnlockedForTest() {
        return ssoEditorCard != null && ssoEditorCard.isVisible()
                && (ssoLockedCard == null || !ssoLockedCard.isVisible());
    }

    boolean isLlmSsoVisibleForTest() {
        return llmAuthModeCombo.isVisible();
    }

    boolean isHubSsoVisibleForTest() {
        return hubAuthModeCombo.isVisible() && hubBaseUrlField.isVisible();
    }

    boolean isEmailByoaVisibleForTest() {
        return emailByoaToggle.isVisible();
    }

    boolean isEmailByoaCalloutVisibleForTest() {
        return emailByoaCalloutPanel.isVisible();
    }

    boolean isCalendarByoaVisibleForTest() {
        return calendarByoaToggle.isVisible();
    }

    boolean isCalendarByoaCalloutVisibleForTest() {
        return calendarByoaCalloutPanel.isVisible();
    }

    void configureSsoProfileForTest(
            String id,
            String displayName,
            String issuer,
            String clientId,
            String clientSecret,
            String truststorePath,
            String truststorePassword
    ) {
        configureSsoProfileForTest(id, displayName, issuer, clientId, null, null,
                clientSecret, truststorePath, truststorePassword);
    }

    void configureSsoProfileForTest(
            String id,
            String displayName,
            String issuer,
            String clientId,
            String audience,
            String resource,
            String clientSecret,
            String truststorePath,
            String truststorePassword
    ) {
        addNewSsoProfile();
        ssoProfileIdField.setText(id);
        ssoDisplayNameField.setText(displayName);
        ssoIssuerField.setText(issuer);
        ssoClientIdField.setText(clientId);
        ssoAudienceField.setText(audience == null ? "" : audience);
        ssoResourceField.setText(resource == null ? "" : resource);
        ssoClientSecretField.setText(clientSecret == null ? "" : clientSecret);
        ssoTruststorePathField.setText(truststorePath == null ? "" : truststorePath);
        ssoTruststorePasswordField.setText(truststorePassword == null ? "" : truststorePassword);
        ssoDefaultCheck.setSelected(true);
        commitCurrentSsoProfileForm();
    }

    void updateSsoAudienceAndResourceForTest(String profileId, String audience, String resource) {
        loadSsoProfileForm(profileId);
        ssoAudienceField.setText(audience == null ? "" : audience);
        ssoResourceField.setText(resource == null ? "" : resource);
        commitCurrentSsoProfileForm();
    }

    String ssoAudienceTextForTest() {
        return ssoAudienceField.getText();
    }

    String ssoResourceTextForTest() {
        return ssoResourceField.getText();
    }

    void configureEmailByoaForTest(
            String emailAddress,
            EmailConfig.Provider provider,
            String clientId,
            String tenantId,
            String clientSecret
    ) {
        addNewEmailAccount();
        emailAddressField.setText(emailAddress);
        emailProviderCombo.setSelectedItem(provider);
        emailByoaClientIdField.setText(clientId == null ? "" : clientId);
        emailByoaTenantIdField.setText(tenantId == null ? "" : tenantId);
        emailByoaClientSecretField.setText(clientSecret == null ? "" : clientSecret);
        commitCurrentEmailAccountForm();
    }

    void saveAllConfigurationsForTest() {
        saveSsoConfiguration();
        saveLlmConfiguration();
        saveStudioConfiguration();
        saveEmailConfiguration();
        saveCalendarConfiguration();
    }

    /**
     * Formats a user-facing description of where a secret is stored or would be saved.
     * @param secrets the secret store.
     * @param id the secret identifier.
     * @return the localized status text.
     */
    static String formatSecretStatus(SecretStore secrets, SecretId id) {
        if (secrets == null) {
            return bundle.getString("StatusUnavailable");
        }
        try {
            return switch (secrets.status(id)) {
                case SecretStatus.InEnvironment(String envVar) ->
                        MessageFormat.format(bundle.getString("StatusInEnvironment"), envVar);
                case SecretStatus.InKeyring _ ->
                        bundle.getString("StatusInKeyring");
                case SecretStatus.InFile _ ->
                        bundle.getString("StatusInFile");
                case SecretStatus.Absent _ -> {
                    var target = secrets.whereASaveWouldStoreIt();
                    if (target.isEmpty()) {
                        yield bundle.getString("StatusUnavailable");
                    }
                    yield switch (target.get()) {
                        case SecretStatus.InKeyring _ -> bundle.getString("StatusAbsentKeyring");
                        case SecretStatus.InFile _ -> bundle.getString("StatusAbsentFile");
                    };
                }
            };
        } catch (SecretStoreException ex) {
            logger.warn("Failed to check status for secret '{}': {}", id.name(), ex.getMessage());
            return bundle.getString("StatusUnavailable");
        }
    }

    private JPanel createButtonPane() {
        JPanel pane = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        pane.setBorder(new EmptyBorder(0, 0, 0, 10));
        JButton okButton = new JButton(bundle.getString("OK"));
        JButton cancelButton = new JButton(bundle.getString("Cancel"));
        pane.add(okButton);
        pane.add(cancelButton);
        getRootPane().setDefaultButton(okButton);

        okButton.addActionListener((e) -> {
            saveSsoConfiguration();
            saveLlmConfiguration();
            saveStudioConfiguration();
            saveEmailConfiguration();
            saveCalendarConfiguration();
            SmileStudio.updateLLM();
            SmileStudio.refreshModelSelectors();
            dispose();
        });

        cancelButton.addActionListener((e) -> dispose());
        return pane;
    }

    private void saveServiceSecret(String service, String label, SecretId id, String value) {
        prefs.remove(service + API_KEY);
        if (secrets == null) {
            return;
        }
        String initial = initialSecrets.getOrDefault(service, "").strip();
        try {
            if (value.isEmpty()) {
                if (!initial.isEmpty()) {
                    secrets.remove(id);
                }
            } else if (!value.equals(initial)) {
                secrets.save(id, value);
            }
        } catch (IllegalArgumentException | SecretStoreException ex) {
            logger.error("Failed to save API key for {}: {}", label, ex.getMessage());
            JOptionPane.showMessageDialog(
                    this,
                    MessageFormat.format(bundle.getString("SecretSaveError"), label, ex.getMessage()),
                    bundle.getString("Title"),
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    @Override
    public void actionPerformed(ActionEvent e) {
        if (e.getSource() == llmProviderCombo && !suppressLlmComboEvents) {
            updateLlmProviderFieldStates(true);
        }
    }
}
