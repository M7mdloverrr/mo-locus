package dev.locus.feature.onboarding

import dev.locus.core.ui.userText
import dev.locus.core.data.di.IoDispatcher
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.agent.home.AgentHome.PersonaFile
import dev.locus.core.agent.integrations.Integration
import dev.locus.core.agent.integrations.Integrations
import dev.locus.core.agent.integrations.EmailConfig
import dev.locus.core.agent.integrations.Ntfy
import dev.locus.core.data.agent.HelperModel
import dev.locus.core.data.auth.ChatGptSignIn
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.ssh.SshService
import dev.locus.core.designsystem.UiText
import dev.locus.core.data.linux.LinuxPackage
import dev.locus.core.data.linux.LinuxSetup
import dev.locus.core.data.linux.LinuxSetupState
import dev.locus.core.data.linux.PackageState
import dev.locus.core.linux.LinuxEnvironment
import dev.locus.core.linux.LinuxStatus
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.ProviderPreset
import dev.locus.core.model.ProviderPresets
import dev.locus.core.model.Role
import dev.locus.core.model.SshAuth
import dev.locus.core.model.SshHost
import dev.locus.core.model.SetupItem
import dev.locus.core.data.integrations.TelegramSetup
import dev.locus.core.ui.TelegramActions
import dev.locus.core.ui.integrationRows
import dev.locus.core.ui.sshEditorSave
import dev.locus.core.ui.sshSecretReady
import dev.locus.core.ui.toUiText
import dev.locus.core.ondevice.ModelState
import dev.locus.core.ondevice.OnDeviceEngines
import dev.locus.core.ondevice.OnDeviceModel
import dev.locus.core.ondevice.OnDeviceModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.UUID
import javax.inject.Inject

enum class Step(@StringRes val titleRes: Int, val skippable: Boolean) {
    Intro(R.string.onboarding_step_intro, false),
    Privacy(R.string.onboarding_step_privacy, false),
    Provider(R.string.onboarding_step_provider, true),
    Identity(R.string.onboarding_step_identity, true),
    Linux(R.string.onboarding_step_linux, true),
    Ssh(R.string.onboarding_step_ssh, true),
    Connectors(R.string.onboarding_step_connectors, true),
    Test(R.string.onboarding_step_test, true),
    Done(R.string.onboarding_step_done, false),
}

/** What the app already has, read from the repositories. */
data class OnboardingUiState(
    val providers: List<ProviderConfig> = emptyList(),
    val defaultProviderId: String? = null,
    val onDeviceModels: List<Pair<OnDeviceModel, ModelState>> = emptyList(),
    val linux: LinuxStatus = LinuxStatus.NotInstalled,
    val sshHosts: List<SshHost> = emptyList(),
    val integrations: List<Pair<Integration, Boolean>> = emptyList(),
) {
    val defaultProvider: ProviderConfig? get() = providers.firstOrNull { it.id == defaultProviderId } ?: providers.firstOrNull()
}

/**
 * A one-off action's progress: running, a result to show, or an error. Both are [UiText]: our own words,
 * or what the action returned (command output, a fingerprint, an error from the data layer) as it is.
 */
data class Job(val running: Boolean = false, val result: UiText? = null, val error: UiText? = null) {
    companion object {
        val Running = Job(running = true)
    }
}

/** The provider being set up on the model step. */
data class ProviderDraft(
    val preset: ProviderPreset,
    val id: String = UUID.randomUUID().toString(),
    val baseUrl: String = preset.baseUrl,
    val key: String = "",
    val model: String = preset.model,
    val contextWindow: Int? = null,
    /** A ChatGPT draft has finished "Continue with ChatGPT". */
    val signedIn: Boolean = false,
) {
    val onDevice get() = preset.format == ApiFormat.ON_DEVICE
    val signsIn get() = preset.format == ApiFormat.CHATGPT
    private val hasCredential get() = if (signsIn) signedIn else !preset.requiresKey || key.isNotBlank()
    val canSave get() = model.isNotBlank() && (onDevice || baseUrl.isNotBlank()) && hasCredential
    val canListModels get() = !onDevice && baseUrl.isNotBlank() && hasCredential

    fun config() = ProviderConfig(
        id = id,
        name = if (onDevice) "On this phone" else preset.name,
        format = preset.format,
        baseUrl = baseUrl.trim().trimEnd('/'),
        model = model.trim(),
        requiresKey = preset.requiresKey,
        contextWindow = contextWindow,
    )
}

/** The machine being added on the SSH step. The key and the password are kept apart, as in Settings. */
data class SshDraft(
    val alias: String = "",
    val host: String = "",
    val port: String = "22",
    val user: String = "",
    val method: SshAuth = SshAuth.KEY,
    val privateKey: String = "",
    val password: String = "",
    val passphrase: String = "",
    val fingerprint: String? = null,
) {
    /** A new machine: needs a key or password unless it logs in without authentication. */
    val canSave get() = user.isNotBlank() && fingerprint != null && sshSecretReady(method, method, isNew = true, privateKey, password)
}

/**
 * First-run setup. Form drafts live here as Compose state (not in a flow) so text fields update
 * synchronously, and survive rotation with the ViewModel; the current step also survives process
 * death through [SavedStateHandle]. API keys are deliberately never put in saved state.
 */
@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val saved: SavedStateHandle,
    private val settings: SettingsRepository,
    private val catalog: ToolCatalog,
    private val models: OnDeviceModels,
    private val engines: OnDeviceEngines,
    private val linuxEnv: LinuxEnvironment,
    private val setup: LinuxSetup,
    private val ssh: SshService,
    private val library: LibraryRepository,
    private val conversations: ConversationRepository,
    private val home: AgentHome,
    private val access: ProviderAccess,
    private val chatGpt: ChatGptSignIn,
    private val helper: HelperModel,
    telegramSetup: TelegramSetup,
    emailSetup: dev.locus.core.data.integrations.EmailSetup,
    reachMeSetup: dev.locus.core.data.integrations.ReachMeSetup,
    private val updates: dev.locus.core.data.updates.Updates,
    /** Where the persona files are read and written: Dispatchers.IO in the app, the test graph's IO in tests. */
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : ViewModel() {

    /**
     * How many chats were imported from ChatGPT or Claude, for the Done step's import row
     * (docs/design/import-chats.md): the import runs in Settings, and back returns to that step.
     */
    val importedChats: StateFlow<Int> =
        conversations.all.map { list -> list.count { dev.locus.core.model.ImportedChats.isImported(it.id) } }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** Whether this build can check GitHub for updates, so the privacy step asks (docs/design/updates.md). */
    val offerUpdateCheck: Boolean get() = updates.availability.canSchedule

    /** The update check's setting; off until the user turns it on. */
    val updateCheck: StateFlow<Boolean> = updates.enabled.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), false)

    fun setUpdateCheck(on: Boolean) {
        viewModelScope.launch { updates.setEnabled(on) }
    }

    /** The Telegram sheet's actions, the same as in Settings → Integrations. */
    val telegram = TelegramActions.of(telegramSetup, viewModelScope)

    /** The Email sheet's actions, the same as in Settings → Integrations. */
    val email = dev.locus.core.ui.EmailActions.of(emailSetup, viewModelScope)

    /** The Gotify and Webhook sheets' actions, the same as in Settings → Integrations. */
    val reachMe = dev.locus.core.ui.ReachMeActions.of(reachMeSetup, viewModelScope)

    val uiState: StateFlow<OnboardingUiState> = combine(
        settings.settings,
        models.states,
        linuxEnv.status,
        settings.integrationKeys,
        telegramSetup.connected,
    ) { s, modelStates, linux, keys, telegramConnected ->
        OnboardingUiState(
            providers = s.providers,
            defaultProviderId = s.defaultProviderId,
            onDeviceModels = models.catalog.map { it to (modelStates[it.id] ?: ModelState.NotDownloaded) },
            linux = linux,
            sshHosts = s.sshHosts,
            // Telegram opens its own sheet (token, then the chat found after messaging the bot), and shows
            // as connected only when what's saved parses.
            integrations = integrationRows(keys, telegramConnected),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OnboardingUiState())

    // ---- Steps ----------------------------------------------------------------------------------

    var step by mutableStateOf(Step.entries.getOrElse(saved[STEP] ?: 0) { Step.Intro })
        private set

    fun go(to: Step) {
        step = to
        saved[STEP] = to.ordinal
    }

    fun next() = Step.entries.getOrNull(step.ordinal + 1)?.let(::go)

    /** False on the first step, so the caller can leave onboarding instead. */
    fun back(): Boolean = Step.entries.getOrNull(step.ordinal - 1)?.let { go(it); true } ?: false

    // ---- Privacy --------------------------------------------------------------------------------

    var consent by mutableStateOf(saved[CONSENT] ?: false)
        private set
    var profile by mutableStateOf<PermissionProfile?>(null)
        private set

    fun agree(value: Boolean) {
        consent = value
        saved[CONSENT] = value
    }

    fun pickProfile(value: PermissionProfile) {
        profile = value
    }

    /** Applies the chosen profile, if any, when the user moves on from the privacy step. */
    fun applyProfile() {
        val chosen = profile ?: return
        viewModelScope.launch { settings.setToolPolicies(chosen.overrides(catalog.registry.all)) }
    }

    // ---- Model provider -------------------------------------------------------------------------

    val presets = ProviderPresets.all

    var provider by mutableStateOf<ProviderDraft?>(null)
        private set
    var remoteModels by mutableStateOf<List<RemoteModel>>(emptyList())
        private set
    var modelList by mutableStateOf(Job())
        private set
    var providerSave by mutableStateOf(Job())
        private set

    var chatGptSignIn by mutableStateOf(Job())
        private set
    /** Shown once after a first ChatGPT sign-in: requests now use the user's plan. */
    var chatGptWelcome by mutableStateOf(false)
        private set

    fun pickPreset(preset: ProviderPreset?) {
        provider?.takeIf { it.signsIn && it.signedIn }?.let { discardChatGpt(it.id) }
        chatGptSignIn = Job()
        val onDevice = preset?.format == ApiFormat.ON_DEVICE
        provider = preset?.let { ProviderDraft(it, model = if (onDevice) models.catalog.first().id else it.model) }
        remoteModels = emptyList()
        modelList = Job()
        providerSave = Job()
    }

    fun editProvider(change: (ProviderDraft) -> ProviderDraft) {
        provider = provider?.let(change)
        providerSave = Job()
    }

    fun loadModels() {
        val draft = provider?.takeIf { it.canListModels } ?: return
        runJob(modelList, { modelList = it }) {
            val list = settings.listModels(draft.config(), draft.key.trim().takeIf { it.isNotBlank() })
            // The draft may have changed provider while this was loading.
            if (provider?.id == draft.id) remoteModels = list
            if (list.isEmpty()) UiText.Res(R.string.onboarding_provider_no_models) else UiText.Plural(R.plurals.onboarding_provider_models_found, list.size)
        }
    }

    private var chatGptSignInJob: kotlinx.coroutines.Job? = null

    /** "Continue with ChatGPT" for the draft: the browser sign-in, then its models. */
    fun signInChatGpt() {
        val draft = provider?.takeIf { it.signsIn } ?: return
        chatGptSignInJob = runJob(chatGptSignIn, { chatGptSignIn = it }) {
            val first = chatGpt.signIn(draft.id)
            if (provider?.id == draft.id) {
                provider = provider?.copy(signedIn = true)
                chatGptWelcome = first
                loadModels()
            }
            chatGpt.email(draft.id)?.let { UiText.Res(R.string.onboarding_provider_signed_in_as, it) } ?: UiText.Res(R.string.onboarding_provider_signed_in)
        }
    }

    /** Stops waiting for the browser sign-in (the user changed their mind there). */
    fun cancelChatGptSignIn() {
        chatGptSignInJob?.cancel()
        chatGptSignInJob = null
    }

    fun dismissChatGptWelcome() {
        chatGptWelcome = false
    }

    /** A sign-in for a draft that was never saved shouldn't linger in the vault. */
    private fun discardChatGpt(id: String) = viewModelScope.launch {
        if (settings.current().providers.none { it.id == id }) runCatching { chatGpt.forget(id) }
    }

    fun downloadModel(id: String) = viewModelScope.launch { models.download(id, settings.current().power.downloadsUnmeteredOnly) }

    /** Goes ahead on mobile data with a download that was waiting for Wi-Fi. */
    fun downloadModelOverAnyNetwork(id: String) = models.downloadOverAnyNetwork(id)

    /** A warning when this phone has less memory than the model is meant for (or is low right now). */
    fun ramWarning(id: String): String? {
        val model = models.model(id) ?: return null
        return models.ramCheck(id)?.let { dev.locus.core.ondevice.MemoryGate.warning(model.name, it) }
    }
    fun pauseModel(id: String) = models.cancel(id)

    /** Saves the draft and makes it the default for new chats. */
    fun saveProvider() {
        val draft = provider?.takeIf { it.canSave } ?: return
        runJob(providerSave, { providerSave = it }) {
            settings.saveProvider(draft.config(), draft.key.trim().takeIf { it.isNotBlank() })
            settings.setDefaultProvider(draft.id)
            // A new default model deserves a fresh check.
            modelTest = Job()
            UiText.Res(R.string.onboarding_provider_saved_default)
        }
    }

    fun useExisting(id: String) = viewModelScope.launch {
        settings.setDefaultProvider(id)
        modelTest = Job()
    }

    // ---- Identity -------------------------------------------------------------------------------

    /** The questionnaire's answers. */
    var answers by mutableStateOf(PersonaAnswers())
        private set
    /** False until the existing files and answers are read, so nothing typed early is overwritten. */
    var personaLoaded by mutableStateOf(false)
        private set
    /** True once the persona files (or saved answers) are known to exist, so Quick start doesn't defer them. */
    var hasPersona by mutableStateOf(false)
        private set
    /**
     * Text edited directly, written by the model, or found on disk that the answers wouldn't
     * produce. Null means the files follow the answers.
     */
    var personaOverride by mutableStateOf<PersonaFiles?>(null)
        private set
    var identitySave by mutableStateOf(Job())
        private set
    var personaPolish by mutableStateOf(Job())
        private set

    /** What will be written on save. */
    val personaPreview: PersonaFiles get() = personaOverride ?: PersonaTemplates.generate(answers)

    private val answersFile get() = java.io.File(home.dir, ANSWERS_FILE)

    /**
     * Persona files changed outside Locus and held for review ([AgentHome.personaChanges]), with the
     * changed text. New chats use the version the user saved until they keep or discard the change.
     */
    var personaChanges by mutableStateOf<Map<PersonaFile, String>>(emptyMap())
        private set
    var personaReview by mutableStateOf(Job())
        private set

    init {
        viewModelScope.launch { loadPersona() }
    }

    private suspend fun loadPersona() {
        val (existing, saved, changes) = withContext(io) {
            // First, so a change made outside Locus is held for review before the files are read.
            val changes = runCatching { home.personaChanges() }.getOrDefault(emptyMap())
            val files = PersonaFiles(
                home.readPersona(PersonaFile.IDENTITY),
                home.readPersona(PersonaFile.SOUL),
                home.readPersona(PersonaFile.USER),
                home.readPersona(PersonaFile.AGENTS),
            )
            Triple(files, answersFile.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() }?.let(PersonaTemplates::decode), changes)
        }
        personaChanges = changes
        val loaded = saved?.first ?: PersonaTemplates.fromFiles(existing, deviceDefaults())
        answers = loaded
        val hasFiles = PersonaFile.entries.any { existing[it].isNotBlank() }
        personaOverride = existing.takeIf { hasFiles && it.fingerprint() != PersonaTemplates.generate(loaded).fingerprint() }
        hasPersona = hasFiles || saved != null
        personaLoaded = true
    }

    /** The user read a persona change made outside Locus and keeps it: new chats use it. */
    fun keepPersonaChange(file: PersonaFile) {
        runJob(personaReview, { personaReview = it }) {
            withContext(io) { home.keepPersonaChange(file) }
            loadPersona()
            UiText.Res(R.string.onboarding_identity_change_kept, file.fileName)
        }
    }

    /** The user discards a persona change made outside Locus; the saved version stays. */
    fun discardPersonaChange(file: PersonaFile) {
        runJob(personaReview, { personaReview = it }) {
            personaChanges = withContext(io) {
                home.discardPersonaChange(file)
                home.personaChanges()
            }
            UiText.Res(R.string.onboarding_identity_change_discarded, file.fileName)
        }
    }

    fun editAnswers(change: (PersonaAnswers) -> PersonaAnswers) {
        answers = change(answers)
        identitySave = Job()
    }

    /** Sets the text from the advanced editor; null goes back to generating it from the answers. */
    fun setPersonaText(files: PersonaFiles?) {
        personaOverride = files?.takeIf { it.fingerprint() != PersonaTemplates.generate(answers).fingerprint() }
        identitySave = Job()
        personaPolish = Job()
    }

    /** True when there's a cloud model to polish the text with (on-device is too slow for this). */
    fun canPolish(state: OnboardingUiState) = state.defaultProvider?.let { it.format != ApiFormat.ON_DEVICE } == true

    /** Turns the answers into polished files with the user's model; the templates stay on failure. */
    fun polishPersona() {
        val a = answers
        val drafts = PersonaTemplates.generate(a)
        runJob(personaPolish, { personaPolish = it }) {
            val s = settings.current()
            val provider = s.provider(s.defaultProviderId) ?: s.providers.firstOrNull() ?: fail(R.string.onboarding_identity_polish_no_model)
            val reply = helper.complete(provider, PersonaTemplates.polishPrompt(a, drafts), maxOutputTokens = 1_500, timeoutMs = 90_000)
                ?: fail(R.string.onboarding_identity_polish_no_answer)
            val files = PersonaTemplates.parsePolished(reply, a)
                ?: fail(R.string.onboarding_identity_polish_bad_reply)
            personaOverride = files
            UiText.Res(R.string.onboarding_identity_polished)
        }
    }

    /** Writes IDENTITY.md, SOUL.md, USER.md and AGENTS.md, plus the answers; new chats pick them up. */
    fun saveIdentity(then: () -> Unit = {}) {
        val a = answers
        val files = personaPreview
        runJob(identitySave, { identitySave = it }, onSuccess = { then() }) {
            withContext(io) {
                PersonaFile.entries.forEach { home.writePersona(it, files[it]) }
                answersFile.writeText(PersonaTemplates.encode(a, files))
            }
            hasPersona = true
            // Saved here or from Settings → Agent identity: Home's "Name your agent" card goes.
            settings.clearSetup(setOf(SetupItem.Identity))
            UiText.Res(R.string.onboarding_identity_saved)
        }
    }

    private fun deviceDefaults(): PersonaAnswers {
        val locale = java.util.Locale.getDefault()
        return PersonaAnswers(
            timeZone = java.util.TimeZone.getDefault().id,
            location = locale.getDisplayCountry(java.util.Locale.ENGLISH),
            language = locale.getDisplayLanguage(java.util.Locale.ENGLISH),
        )
    }

    // ---- Linux ----------------------------------------------------------------------------------
    // Installing is LinuxSetup's (core/data), shared with the Workspace's Linux card; it runs as a
    // foreground job, so it carries on after setup closes. Only the ticked packages live here.

    /** The packages ticked to install. */
    var packages by mutableStateOf(setOf(LinuxPackage.Python, LinuxPackage.Git))
        private set

    /** Install progress: the current phase and each package's state. */
    val linuxSetup: StateFlow<LinuxSetupState> = setup.state

    fun togglePackage(p: LinuxPackage) {
        if (setup.state.value.packages[p] == PackageState.Installed) return
        packages = if (p in packages) packages - p else packages + p
    }

    /** Checks which offered packages are already installed (`apk info -e`), when Linux is ready. */
    fun refreshPackages() = setup.refreshPackages()

    /** Installs Alpine if needed, then each ticked package that isn't installed yet. */
    fun setUpLinux(withPackages: Boolean = true) {
        val installed = setup.state.value.installedPackages
        setup.install(if (withPackages) packages - installed else emptySet())
    }

    /** Cancels an install in progress; what it downloaded is deleted. */
    fun cancelLinux() = setup.cancel()

    // ---- Jobs -----------------------------------------------------------------------------------

    /**
     * Runs one action on the main thread's scope: [set] gets Running, then the result or the error.
     * Ignored while [current] is still running, so double taps don't start it twice.
     */
    private fun runJob(
        current: Job,
        set: (Job) -> Unit,
        onSuccess: () -> Unit = {},
        block: suspend () -> UiText?,
    ): kotlinx.coroutines.Job? {
        if (current.running) return null
        set(Job.Running)
        return viewModelScope.launch {
            try {
                set(Job(result = block()))
                onSuccess()
            } catch (e: TimeoutCancellationException) {
                set(Job(error = UiText.Res(R.string.onboarding_job_timed_out)))
            } catch (e: CancellationException) {
                set(Job())
                throw e
            } catch (e: Failure) {
                set(Job(error = e.text))
            } catch (e: Throwable) {
                set(Job(error = e.userText(UiText.Plain(e.toString()))))
            }
        }
    }

    // ---- SSH ------------------------------------------------------------------------------------

    var sshDraft by mutableStateOf(SshDraft())
        private set
    var sshProbe by mutableStateOf(Job())
        private set
    var sshSave by mutableStateOf(Job())
        private set

    fun editSsh(change: (SshDraft) -> SshDraft) {
        val before = sshDraft
        sshDraft = change(before).let { d ->
            // A different address means a different host key: ask again.
            if (d.host != before.host || d.port != before.port) d.copy(fingerprint = null) else d
        }
        if (sshDraft.fingerprint == null) sshProbe = Job()
        sshSave = Job()
    }

    fun probeSsh() {
        val d = sshDraft
        val port = d.port.toIntOrNull() ?: 22
        runJob(sshProbe, { sshProbe = it }) {
            val fp = ssh.probeFingerprint(d.host.trim(), port)
            // Only if the address wasn't changed while connecting.
            if (sshDraft.host == d.host && sshDraft.port == d.port) sshDraft = sshDraft.copy(fingerprint = fp)
            UiText.Plain(fp)
        }
    }

    /** Saves the machine with the fingerprint the user just confirmed. */
    fun saveSsh() {
        val d = sshDraft
        val fp = d.fingerprint ?: return
        val host = SshHost(
            id = UUID.randomUUID().toString(),
            alias = d.alias.trim().ifBlank { d.host.trim() },
            host = d.host.trim(),
            port = d.port.toIntOrNull() ?: 22,
            user = d.user.trim(),
            auth = d.method.id,
            fingerprint = fp,
        )
        if (!d.canSave) return
        val save = sshEditorSave(host, d.privateKey, d.password, d.passphrase)
        runJob(sshSave, { sshSave = it }) {
            settings.saveSshHost(save.host, save.password, save.privateKey, save.passphrase)
            sshDraft = SshDraft()
            sshProbe = Job()
            UiText.Res(R.string.onboarding_added, host.alias)
        }
    }

    // ---- Connectors -----------------------------------------------------------------------------

    var mcpAdd by mutableStateOf(Job())
        private set
    private var mcpRun: kotlinx.coroutines.Job? = null

    fun setIntegrationKey(integration: Integration, key: String?) = viewModelScope.launch { settings.setIntegrationKey(integration.secret, key) }

    /** Without a token, a server that needs sign-in opens the browser to sign in. */
    fun addMcp(name: String, url: String, token: String) {
        runJob(mcpAdd, { mcpAdd = it }) {
            library.addMcpServer(name, url, token.takeIf { it.isNotBlank() })
            UiText.Res(R.string.onboarding_added, name.trim())
        }?.let { mcpRun = it }
    }

    /** Stops waiting, e.g. for a browser sign-in the user abandoned. */
    fun cancelMcp() {
        mcpRun?.cancel()
        mcpRun = null
    }

    // ---- Check ----------------------------------------------------------------------------------

    var modelTest by mutableStateOf(Job())
        private set
    var linuxTest by mutableStateOf(Job())
        private set

    /** One tiny request to the default model, without tools, to prove the key and model work. */
    fun testModel() {
        val started = System.currentTimeMillis()
        runJob(modelTest, { modelTest = it }) {
            val s = settings.current()
            val provider = s.provider(s.defaultProviderId) ?: fail(R.string.onboarding_test_no_model)
            val model = if (provider.format == ApiFormat.ON_DEVICE) {
                if (!models.isReady(provider.model)) fail(R.string.onboarding_test_model_downloading)
                engines.chatModel(provider.model)
            } else {
                access.problem(provider)?.let { throw Failure(it.text.toUiText()) }
                access.chatModel(provider.copy(maxOutputTokens = 1_000, effort = "low"))
            }
            val message = Message(UUID.randomUUID().toString(), "onboarding", Role.USER, listOf(Part.Text(TEST_PROMPT)), started)
            // On-device models load into memory on first use, which takes a while.
            val reply = withTimeout(if (provider.format == ApiFormat.ON_DEVICE) 180_000 else 60_000) {
                var text = ""
                model.stream(ChatRequest(system = "", messages = listOf(message), tools = emptyList())).collect { e ->
                    if (e is ChatEvent.Completed) text = e.turn.text
                }
                text.trim().take(200)
            }
            // The reply is shown as the model wrote it, in quotes; "(empty reply)" is ours.
            UiText.Res(
                R.string.onboarding_test_model_reply,
                dev.locus.core.model.ModelNames.short(provider.model),
                if (reply.isBlank()) UiText.Res(R.string.onboarding_test_empty_reply) else UiText.Plain(reply),
                (System.currentTimeMillis() - started) / 100 / 10.0,
            )
        }
    }

    fun testLinux() {
        runJob(linuxTest, { linuxTest = it }) {
            val r = linuxEnv.run("uname -a && cat /etc/alpine-release", timeoutMs = 30_000)
            if (r.exitCode != 0) {
                r.output.trim().takeIf { it.isNotBlank() }?.let(::error)
                if (r.timedOut) fail(R.string.onboarding_test_linux_timed_out) else fail(R.string.onboarding_test_linux_exited, r.exitCode.toString())
            }
            UiText.Plain(r.output.trim())
        }
    }

    // ---- Finish ---------------------------------------------------------------------------------

    /**
     * Marks onboarding done and, when a model is set up, starts a first chat (after the persona was
     * saved, so its frozen system prompt already has the agent's name). Calls back with its id.
     */
    var finishing by mutableStateOf(false)
        private set

    /**
     * The steps Quick start skips that aren't done yet, in order: identity, Linux (unless it's installed or
     * can't run here), SSH machines and connectors (docs/design/onboarding-quick-start.md).
     */
    fun quickStartItems(state: OnboardingUiState): Set<SetupItem> = buildSet {
        if (!hasPersona) add(SetupItem.Identity)
        if (state.linux != LinuxStatus.Ready && state.linux !is LinuxStatus.Unavailable) add(SetupItem.Linux)
        if (state.sshHosts.isEmpty()) add(SetupItem.Ssh)
        if (state.integrations.none { it.second }) add(SetupItem.Connectors)
    }

    /**
     * Quick start, from the model step: finishes setup now and leaves the skipped steps on Home as setup
     * cards. Lands on Home rather than in a chat, so the first card is in view next to the ask bar.
     */
    fun quickStart(state: OnboardingUiState, onDone: (String?) -> Unit) {
        if (state.providers.isEmpty()) return
        finish(startChat = false, onDone = onDone, deferred = quickStartItems(state))
    }

    fun finish(startChat: Boolean, deferred: Set<SetupItem> = emptySet(), onDone: (String?) -> Unit) {
        if (finishing) return
        finishing = true
        viewModelScope.launch {
            try {
                // Before onboarding is marked done, so Home never shows without its cards.
                if (deferred.isNotEmpty()) settings.deferSetup(deferred)
                settings.setOnboardingDone(true)
                val s = settings.current()
                val chatId = if (startChat && s.providers.isNotEmpty()) runCatching { conversations.create(s.defaultProviderId).id }.getOrNull() else null
                onDone(chatId)
            } finally {
                finishing = false
            }
        }
    }

    /** An action that failed, in our own words. */
    private class Failure(val text: UiText) : Exception()

    private companion object {
        fun fail(id: Int, vararg args: Any): Nothing = throw Failure(UiText.Res(id, *args))

        const val STEP = "step"
        const val CONSENT = "consent"
        const val ANSWERS_FILE = "persona-answers.properties"
        const val TEST_PROMPT = "This is a connection test from the Al-Musaed app. Reply with one short friendly sentence saying you're ready."
    }
}

/**
 * Why [value] can't work as [integration]'s secret, or null when it can (or is empty, or the integration
 * takes a plain key). Saving one that doesn't parse would show Connected while nothing ever works.
 */
internal fun keyProblem(integration: Integration, value: String): UiText? {
    if (value.isBlank()) return null
    return when (integration.id) {
        Integrations.ntfy.id -> if (Ntfy.parse(value) == null) UiText.Res(R.string.onboarding_connectors_ntfy_problem) else null
        // The parser says what's wrong (core's words); ours when it doesn't.
        Integrations.email.id -> runCatching { EmailConfig.parse(value) }.exceptionOrNull()
            ?.let { e -> e.message?.let(UiText::Plain) ?: UiText.Res(R.string.onboarding_connectors_email_problem) }
        else -> null
    }
}
