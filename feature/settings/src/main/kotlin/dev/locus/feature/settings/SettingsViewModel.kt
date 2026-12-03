package dev.locus.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.data.auth.ChatGptSignIn
import dev.locus.core.data.network.NetworkSecretEdits
import dev.locus.core.data.network.SavedNetworkSecrets
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.ssh.SshService
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.ondevice.EngineStatus
import dev.locus.core.data.integrations.TelegramSetup
import dev.locus.core.data.mcp.McpFirstStatus
import dev.locus.core.data.mcp.McpPreference
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import dev.locus.core.ui.TelegramActions
import dev.locus.core.ui.integrationRows
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceModel
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.ondevice.OnDeviceModels
import dev.locus.core.ondevice.MemoryGate
import dev.locus.core.ondevice.RamCheck
import dev.locus.core.ondevice.gguf.GgufModel
import dev.locus.core.ondevice.gguf.GgufModels
import dev.locus.core.model.HelperPrompt
import dev.locus.core.model.HelperPrompts
import dev.locus.core.model.NetworkDefaults
import dev.locus.core.model.SshHost
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** An imported GGUF model in Settings: [ramWarning] when this phone is short of memory for it, [tooLarge] when it can't load at all. */
data class GgufRow(val model: GgufModel, val ramWarning: String?, val tooLarge: Boolean)

/** On-device models' state in one value, so the screen state combines it as one flow. */
private data class OnDeviceSnapshot(
    val states: Map<String, ModelState>,
    val engine: EngineStatus,
    val ramChecks: Map<String, RamCheck>,
    val gguf: List<GgufRow>,
)

data class ProviderRow(
    val config: ProviderConfig,
    val hasKey: Boolean,
    val isDefault: Boolean,
    /** Backup API keys are saved for it (the key pool); names only, never the keys. */
    val hasBackupKeys: Boolean = false,
    /**
     * Its stored effort is the old "high" default and the model's own is lower, so Settings offers the one-tap
     * move ([dev.locus.core.model.EffortDefaults.offersModelDefault]); [modelEffort] is the model's own level.
     */
    val offersModelDefault: Boolean = false,
    val modelEffort: dev.locus.core.model.Effort? = null,
)

/**
 * Settings → Models → a provider → "Models in the picker" (docs/design/model-picker.md): each provider's list as
 * last loaded, the choice the model sheet uses for it, and the catalogue when it's on.
 */
data class PickerModelsState(
    val lists: Map<String, dev.locus.core.data.repository.ModelList> = emptyMap(),
    val choices: Map<String, dev.locus.core.model.PickerChoice> = emptyMap(),
    val catalog: dev.locus.core.llm.ModelCatalogIndex? = null,
)

/** What "Models in the picker" can do: load the lists, change a provider's choice, retry a failed list. */
class PickerModelsActions(
    val prepare: () -> Unit = {},
    val change: (providerId: String, dev.locus.core.model.PickerChange) -> Unit = { _, _ -> },
    val retry: (providerId: String) -> Unit = {},
) {
    companion object {
        val None = PickerModelsActions()
    }
}

data class ToolRow(val name: String, val description: String, val risk: ToolRisk, val policy: ToolPolicy, val isDefault: Boolean, val defaultPolicy: ToolPolicy)

data class SettingsUiState(
    val providers: List<ProviderRow> = emptyList(),
    /** Providers the agent drafted, waiting for review in Settings → Models (docs/design/provider-drafts.md). */
    val providerDrafts: List<ProviderDraftRow> = emptyList(),
    /** Signed-in ChatGPT providers by id, with the account's email when known. */
    val chatGptAccounts: Map<String, String?> = emptyMap(),
    val tools: List<ToolRow> = emptyList(),
    val customInstructions: String = "",
    val reflectAfterTasks: Boolean = true,
    val subagentReportsContinue: Boolean = true,
    val clearColdToolResults: Boolean = true,
    /** Settings → Agent → "Ask before saving to memory" (docs/design/memory-approval.md). */
    val memoryApproval: dev.locus.core.model.MemoryApproval = dev.locus.core.model.MemoryApproval.OUTSIDE_CONTENT,
    /** How long a helper may work, in minutes (Settings → Agent → Helpers). */
    val helperTimeoutMinutes: Int = dev.locus.core.model.HelperTimeLimit.DEFAULT_MINUTES,
    val helperProviderId: String? = null,
    val helperModel: String = "",
    /** With no helper provider: "Automatic" (a cheaper model of each chat's provider) rather than each chat's own. */
    val helperAutomatic: Boolean = true,
    val autoTitle: Boolean = true,
    /** Model details from the models.dev catalogue in the model sheet. */
    val modelCatalog: Boolean = false,
    val suggestFollowUps: Boolean = true,
    /** The user's saved helper prompts; a prompt that isn't here uses its default. */
    val helperPrompts: Map<HelperPrompt, String> = emptyMap(),
    val reviewerMode: ReviewerMode = ReviewerMode.OFF,
    val reviewerApprovesOutward: Boolean = false,
    val sshHosts: List<SshHost> = emptyList(),
    val onDeviceModels: List<Pair<OnDeviceModel, ModelState>> = emptyList(),
    /** Bytes already on the phone for paused downloads (not downloaded, with a partial file), by model id. */
    val pausedBytes: Map<String, Long> = emptyMap(),
    /** The on-device engine: loaded model, real backend, speeds, benchmark. */
    val engine: EngineStatus = EngineStatus(),
    /** Each on-device model against this phone's memory, by model id. */
    val ramChecks: Map<String, RamCheck> = emptyMap(),
    /** Imported GGUF models (llama.cpp), each with what this phone's memory says about it. */
    val ggufModels: List<GgufRow> = emptyList(),
    val integrations: List<Pair<Integration, Boolean>> = emptyList(),
    /** Built-ins that can hand over to the vendor's MCP server, by integration id: what new chats use. */
    val mcpFirst: Map<String, McpFirstStatus> = emptyMap(),
    /** The default proxy and imported certificates (Settings → Network). */
    val network: NetworkDefaults = NetworkDefaults(),
    /** Which header values and proxy credentials are saved, by name only. */
    val networkSecrets: SavedNetworkSecrets = SavedNetworkSecrets(),
    /** The default task budget (tokens, cost, time) for every chat without its own. */
    val taskBudget: dev.locus.core.model.TaskBudget = dev.locus.core.model.TaskBudget(),
    /** Backup models, in the order they're tried (Settings → Models → Backup models). */
    val fallbackModels: List<dev.locus.core.model.ModelRef> = emptyList(),
    /** "Allow for this chat" and "Always allow" rules still in force, newest first (Settings → Permissions → Remembered). */
    val remembered: List<dev.locus.core.model.RememberedApproval> = emptyList(),
    /** Telegram's remote options; remote mode keeps a connection open, so the hub says when it's on. */
    val telegramRemote: dev.locus.core.model.TelegramRemoteSettings = dev.locus.core.model.TelegramRemoteSettings(),
    val loading: Boolean = true,
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settings: SettingsRepository,
    private val catalog: ToolCatalog,
    private val ssh: SshService,
    private val models: OnDeviceModels,
    private val engines: OnDeviceEngines,
    private val gguf: GgufModels,
    private val chatGpt: ChatGptSignIn,
    private val telegram: TelegramSetup,
    private val email: dev.locus.core.data.integrations.EmailSetup,
    private val reachMe: dev.locus.core.data.integrations.ReachMeSetup,
    private val mcpPreference: McpPreference,
    @param:dev.locus.core.data.di.IoDispatcher private val io: kotlinx.coroutines.CoroutineDispatcher,
    /** The models.dev catalogue, when it's on: its hosts count as known providers in a draft's review. */
    private val directory: dev.locus.core.data.repository.ModelDirectory,
    /** For the one-tap move to the model's effort, which keeps existing chats on their level. */
    private val conversations: dev.locus.core.data.repository.ConversationRepository,
) : ViewModel() {

    /** A draft the chat card asked to open (docs/design/provider-drafts.md). */
    val requestedDraft: StateFlow<String?> = dev.locus.core.data.providers.ProviderDraftLinks.requested

    fun draftOpened() = dev.locus.core.data.providers.ProviderDraftLinks.clear()

    /**
     * Approve in the review sheet: the only path from a draft to a provider. The provider is saved and sealed as
     * the editor saves one the user added; a draft gone meanwhile saves nothing.
     */
    fun approveDraft(approval: DraftApproval) = viewModelScope.launch {
        settings.approveProviderDraft(approval.draftId, approval.provider, approval.key, approval.headers)
    }

    fun discardDraft(id: String) = viewModelScope.launch { settings.discardProviderDraft(id) }

    private val catalogHosts = directory.catalog.map { it?.apiHosts().orEmpty() }

    /** Every provider's list and "your models", for "Models in the picker" (docs/design/model-picker.md). */
    val pickerModels: StateFlow<PickerModelsState> = combine(settings.settings, directory.lists, directory.catalog) { s, lists, catalog ->
        PickerModelsState(
            lists = lists,
            choices = s.providers.associate { p ->
                p.id to dev.locus.core.model.PickerModels.view(s, p, (lists[p.id] as? dev.locus.core.data.repository.ModelList.Loaded)?.ids)
            },
            catalog = catalog.takeIf { s.modelCatalog },
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PickerModelsState())

    val pickerActions = PickerModelsActions(
        prepare = { directory.prepare() },
        change = { id, change ->
            viewModelScope.launch {
                settings.changePickerModels(id, (directory.lists.value[id] as? dev.locus.core.data.repository.ModelList.Loaded)?.ids, change)
            }
        },
        retry = { directory.reload(it) },
    )

    /** Whether new chats reach integration [id] through its MCP server; chats that exist keep their tools. */
    fun setUseMcp(id: String, useMcp: Boolean) = viewModelScope.launch { settings.setUseMcpFor(id, useMcp) }

    /** Tries MCP servers set up next to their built-in that haven't been reached yet, so Integrations can say whether they work. */
    fun checkMcpServers() = viewModelScope.launch { runCatching { mcpPreference.checkUntried() } }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val mcpStatuses = mcpPreference.changes
        .mapLatest { runCatching { mcpPreference.statuses() }.getOrDefault(emptyList()).associateBy { it.integration.id } }
        .flowOn(io)

    /** The Telegram sheet's actions. A blank token means the one already saved. */
    val telegramActions = TelegramActions.of(telegram, viewModelScope)

    /** The Email sheet's actions. A blank password means the one already saved. */
    val emailActions = dev.locus.core.ui.EmailActions.of(email, viewModelScope)

    /** The Gotify and Webhook sheets' actions. A blank secret means the one already saved, for the same address. */
    val reachMeActions = dev.locus.core.ui.ReachMeActions.of(reachMe, viewModelScope)

    fun signInChatGpt(providerId: String, onResult: (Result<Boolean>) -> Unit) = viewModelScope.launch {
        onResult(runCatching { chatGpt.signIn(providerId) })
    }

    fun signOutChatGpt(providerId: String, onResult: (Boolean) -> Unit) = viewModelScope.launch {
        onResult(runCatching { chatGpt.signOut(providerId) }.getOrDefault(false))
    }

    /** For a ChatGPT provider that was signed in but never saved. */
    fun discardChatGpt(providerId: String) = viewModelScope.launch {
        if (settings.current().providers.none { it.id == providerId }) runCatching { chatGpt.forget(providerId) }
    }

    fun setIntegrationKey(integration: Integration, key: String?) = viewModelScope.launch { settings.setIntegrationKey(integration.secret, key) }

    fun listModels(config: ProviderConfig, key: String?, onResult: (Result<List<dev.locus.core.llm.RemoteModel>>) -> Unit) = viewModelScope.launch {
        onResult(runCatching { settings.listModels(config, key?.takeIf { it.isNotBlank() }) })
    }

    fun downloadModel(id: String) = viewModelScope.launch { models.download(id, settings.current().power.downloadsUnmeteredOnly) }

    fun downloadModelOverAnyNetwork(id: String) = models.downloadOverAnyNetwork(id)
    fun cancelModel(id: String) = models.cancel(id)
    fun deleteModel(id: String) = viewModelScope.launch {
        // A model that is loaded must be freed before its file goes; not while it is replying.
        if (engines.status.value.modelId == id && !engines.unload()) return@launch
        models.delete(id)
    }

    /** Frees the on-device engine. Refused (no-op) while a reply is being generated. */
    fun unloadModel() = viewModelScope.launch { engines.unload() }

    /** The optional local benchmark. Its result is shown in Settings and stays on the phone. */
    fun benchmarkModel(id: String) = viewModelScope.launch {
        // Failures are recorded in the engine status, which the screen shows.
        runCatching { engines.runBenchmark(id) }
    }

    private val chatGptAccounts = chatGpt.signedIn.map { ids -> ids.associateWith { chatGpt.email(it) } }

    /** Model download states with the engine status; RAM is re-read on each change (lowMemory moves). */
    private val onDevice = combine(models.states, engines.status, gguf.models) { states, status, imported ->
        val memory = models.deviceMemory()
        OnDeviceSnapshot(
            states,
            status,
            models.catalog.associate { it.id to MemoryGate.check(it.minRamGb, memory) },
            imported.map { GgufRow(it, gguf.ramWarning(it), gguf.tooLarge(it)) },
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        combine(settings.settings, catalogHosts, ::Pair), combine(settings.providersWithKeys, settings.networkSecrets, settings.providersWithBackupKeys, ::Triple), onDevice, combine(settings.integrationKeys, telegram.connected, mcpStatuses, ::Triple), chatGptAccounts,
    ) { (s, hosts), (withKeys, networkSecrets, withBackups), local, (integrationKeys, telegramConnected, mcpFirst), accounts ->
        val modelStates = local.states
        SettingsUiState(
            providers = s.providers.map {
                val offer = dev.locus.core.model.EffortDefaults.offersModelDefault(s, it)
                ProviderRow(
                    it, it.id in withKeys, it.id == s.defaultProviderId, it.id in withBackups,
                    offersModelDefault = offer,
                    modelEffort = if (offer) dev.locus.core.model.Effort.modelDefault(it.format, it.baseUrl, it.model) else null,
                )
            },
            providerDrafts = s.providerDrafts.sortedByDescending { it.createdAt }.map { ProviderDraftRow(it, dev.locus.core.model.ProviderDrafts.knownHost(it.host, hosts)) },
            chatGptAccounts = accounts,
            tools = catalog.registry.all.map { tool ->
                val override = s.toolPolicies[tool.spec.name]
                ToolRow(tool.spec.name, tool.spec.description, tool.risk, override ?: tool.defaultPolicy, override == null, tool.defaultPolicy)
            },
            customInstructions = s.customInstructions,
            reflectAfterTasks = s.reflectAfterTasks,
            subagentReportsContinue = s.subagentReportsContinue,
            clearColdToolResults = s.clearColdToolResults,
            memoryApproval = s.memoryApproval,
            helperTimeoutMinutes = dev.locus.core.model.HelperTimeLimit.normalized(s.helperTimeoutMinutes),
            helperProviderId = s.helperProviderId,
            helperModel = s.helperModel,
            helperAutomatic = s.helperAutomatic,
            autoTitle = s.autoTitle,
            modelCatalog = s.modelCatalog,
            suggestFollowUps = s.suggestFollowUps,
            // Only overrides that are in use: one that fails the checks is sent as the default, so it's shown as one.
            helperPrompts = HelperPrompt.entries.filter { HelperPrompts.isCustom(s, it) }.associateWith { HelperPrompts.template(s, it) },
            reviewerMode = s.reviewerMode,
            reviewerApprovesOutward = s.reviewerApprovesOutward,
            sshHosts = s.sshHosts,
            integrations = integrationRows(integrationKeys, telegramConnected),
            mcpFirst = mcpFirst,
            taskBudget = s.taskBudget,
            fallbackModels = s.fallbackModels,
            remembered = s.rememberedApprovals.filterNot { it.expired(System.currentTimeMillis()) }.sortedByDescending { it.createdAt },
            onDeviceModels = models.catalog.map { it to (modelStates[it.id] ?: ModelState.NotDownloaded) },
            pausedBytes = models.catalog.filter { (modelStates[it.id] ?: ModelState.NotDownloaded) == ModelState.NotDownloaded }
                .associate { it.id to models.partialBytes(it.id) }.filterValues { it > 0 },
            network = s.network,
            networkSecrets = networkSecrets,
            engine = local.engine,
            ramChecks = local.ramChecks,
            ggufModels = local.gguf,
            telegramRemote = s.telegramRemote,
            loading = false,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    /**
     * [apiKey] null keeps the stored key; empty removes it. [network] holds new header values and proxy
     * credentials. [backupKeys] works like [apiKey], for the backup keys (commas or new lines between them).
     */
    fun saveProvider(config: ProviderConfig, apiKey: String?, network: NetworkSecretEdits = NetworkSecretEdits(), backupKeys: String? = null) =
        viewModelScope.launch { settings.saveProvider(config, apiKey, network, backupKeys) }

    /** The backup models, in order. */
    fun setFallbackModels(models: List<dev.locus.core.model.ModelRef>) = viewModelScope.launch { settings.setFallbackModels(models) }

    fun deleteProvider(id: String) = viewModelScope.launch { settings.deleteProvider(id) }

    /**
     * The effort offer's tap: provider [id] moves from the old "high" to the model's own effort for new chats;
     * chats that already have messages keep High, so their prompt cache holds (docs/design/cost.md#effort).
     */
    fun useModelDefaultEffort(id: String) = viewModelScope.launch { conversations.moveToModelDefaultEffort(id) }

    /** The effort offer's Keep High: nothing changes, and the offer doesn't come back. */
    fun keepProviderEffort(id: String) = viewModelScope.launch { settings.keepProviderEffort(id) }

    fun setDefault(id: String) = viewModelScope.launch { settings.setDefaultProvider(id) }

    fun setPolicy(tool: ToolRow, policy: ToolPolicy) = viewModelScope.launch {
        settings.setToolPolicy(tool.name, policy.takeUnless { it == tool.defaultPolicy })
    }

    fun saveInstructions(text: String) = viewModelScope.launch { settings.setCustomInstructions(text) }

    fun setTaskBudget(budget: dev.locus.core.model.TaskBudget) = viewModelScope.launch { settings.setTaskBudget(budget) }

    fun setReflectAfterTasks(enabled: Boolean) = viewModelScope.launch { settings.setReflectAfterTasks(enabled) }
    fun setSubagentReportsContinue(enabled: Boolean) = viewModelScope.launch { settings.setSubagentReportsContinue(enabled) }
    fun setClearColdToolResults(enabled: Boolean) = viewModelScope.launch { settings.setClearColdToolResults(enabled) }
    fun setMemoryApproval(approval: dev.locus.core.model.MemoryApproval) = viewModelScope.launch { settings.setMemoryApproval(approval) }
    fun setHelperTimeoutMinutes(minutes: Int) = viewModelScope.launch { settings.setHelperTimeoutMinutes(minutes) }
    fun setHelperModel(providerId: String?, model: String, automatic: Boolean = false) = viewModelScope.launch { settings.setHelperModel(providerId, model, automatic) }
    fun setAutoTitle(enabled: Boolean) = viewModelScope.launch { settings.setAutoTitle(enabled) }

    fun setModelCatalog(enabled: Boolean) = viewModelScope.launch { settings.setModelCatalog(enabled) }
    fun setReviewerMode(mode: ReviewerMode) = viewModelScope.launch { settings.setReviewerMode(mode) }

    /** Revokes a remembered approval: that tool asks again for that scope. */
    fun revokeRemembered(id: String) = viewModelScope.launch { settings.revokeRememberedApproval(id) }

    /** Puts back a rule [revokeRemembered] took away (the snackbar's Undo), with its id, scope and expiry. */
    fun restoreRemembered(rule: dev.locus.core.model.RememberedApproval) = viewModelScope.launch { settings.addRememberedApproval(rule) }
    fun setReviewerApprovesOutward(enabled: Boolean) = viewModelScope.launch { settings.setReviewerApprovesOutward(enabled) }
    fun setSuggestFollowUps(enabled: Boolean) = viewModelScope.launch { settings.setSuggestFollowUps(enabled) }

    /** Saves an edited helper prompt; null (or the default's text) goes back to the default. */
    fun setHelperPrompt(prompt: HelperPrompt, text: String?) = viewModelScope.launch { settings.setHelperPrompt(prompt, text) }

    /** Reads the server's host key fingerprint for the user to confirm. */
    fun probeFingerprint(host: String, port: Int, onResult: (Result<String>) -> Unit) = viewModelScope.launch {
        onResult(runCatching { ssh.probeFingerprint(host, port) })
    }

    fun saveSshHost(host: SshHost, password: String?, privateKey: String?, passphrase: String?) = viewModelScope.launch {
        settings.saveSshHost(host, password, privateKey, passphrase)
    }

    fun deleteSshHost(id: String) = viewModelScope.launch { settings.deleteSshHost(id) }
}
