package dev.locus.feature.chat

import dev.locus.core.designsystem.UiText
import dev.locus.core.model.TaskBudget

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.data.agent.AgentRunner
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PlanRun
import dev.locus.core.data.repository.WorkspaceRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.locus.core.agent.tools.Plans
import dev.locus.core.agent.tools.Todos
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.model.AgentControlTools
import dev.locus.core.model.Branch
import dev.locus.core.model.Effort
import dev.locus.core.model.effectiveModel
import dev.locus.core.model.overrideFor
import dev.locus.core.model.ModeNote
import dev.locus.core.model.startsTurn
import dev.locus.core.model.ProposedPlan
import dev.locus.core.model.TodoItem

/** One row in the transcript. Tool calls are paired with their results for display. */
sealed interface ChatItem {
    val key: String

    /** [branch] is set when this message has alternatives (earlier or later edits of it). */
    data class User(
        override val key: String,
        val text: String,
        val attachments: List<Part.Attachment> = emptyList(),
        val planMode: Boolean = false,
        val branch: Branch? = null,
        /** Sent while the agent worked and read at a step boundary, within the task (see [ModeNote.MID_TASK]). */
        val midTask: Boolean = false,
        /** The element the user picked in the browser and sent with this message: `button “Reserve” · booking.com`. */
        val picked: String? = null,
    ) : ChatItem

    /**
     * The reply that ends a turn (text after the turn's last tool call), with what the whole turn cost.
     * [turn] says where the turn branches; set on the reply that ends a turn.
     */
    data class Assistant(
        override val key: String,
        val text: String,
        val usage: TurnUsage? = null,
        val turn: TurnBranch? = null,
        /** For an on-device reply: backend and speed, shown as "GPU · ≈18 tok/s" ([speedLine]). Not saved; recent replies only. */
        val speed: dev.locus.core.ondevice.TurnSpeed? = null,
        /** When a backup model answered: "Answered by gpt-5.2 · claude-opus-5-5 (Anthropic) couldn't answer". */
        val fallbackNote: UiText? = null,
        /**
         * The receipt of a task that finished normally with this reply: its time and cost join the reply's
         * meta line, and tapping that line opens the receipt. UI only.
         */
        val receipt: dev.locus.core.model.TaskReceipt? = null,
        /**
         * Written after the chat read outside content (docs/design/taint.md, "Links in replies"): its links
         * to sites the user didn't name ask before opening. UI only.
         */
        val outsideContent: Boolean = false,
        /**
         * The model that wrote this reply, set where the turn has alternatives (the ‹ i/n › switcher), so each
         * answer says whose it is (docs/design/compare-models.md). Null for a turn without alternatives.
         */
        val model: dev.locus.core.model.ModelRef? = null,
        /** Set when the turn answered a Compare send: "Keep this one", or that this one was kept. UI only. */
        val compare: ComparePick? = null,
    ) : ChatItem

    /** The end of a turn that has no reply text) (it stopped, failed or ended on a step): its branch controls. */
    data class TurnEnd(override val key: String, val turn: TurnBranch) : ChatItem

    /**
     * Narration between tool steps ("Let me look at…"): shown as a quiet step note, not a reply. The one
     * note of ours is "You ran the blocked call anyway: …" ([ranAnyway]), whose [text] is the call it
     * names; the screen says the sentence in its language ([shown]) and the export in English.
     */
    data class Note(
        override val key: String,
        val text: String,
        val ranAnyway: Boolean = false,
        /** A proposal of this chat's run the user approved in Needs you (docs/design/needs-you.md). */
        val approvedProposal: Boolean = false,
        /** A project rule's run (docs/design/rules.md): [text] is its English line, [ruleOutput] what it printed. */
        val rule: dev.locus.core.model.RuleNote.Info? = null,
        val ruleOutput: String? = null,
    ) : ChatItem {
        /** What the screen shows for this note. */
        fun shown(resources: android.content.res.Resources): String = when {
            ranAnyway -> resources.getString(R.string.chat_note_ran_anyway, text)
            approvedProposal -> resources.getString(R.string.chat_note_proposal_approved, text)
            rule != null -> ruleLine(resources, rule)
            else -> text
        }
    }

    /**
     * Where older messages were summarised; the model only sees the summary from here on. [partial]: a summary
     * of the later part only (Summarise from here), the messages before it still go to the model as they were;
     * [edited]: the user corrected an earlier summary (docs/design/rewind.md).
     */
    data class Checkpoint(
        override val key: String,
        val summary: String,
        val replaced: Int,
        val partial: Boolean = false,
        val edited: Boolean = false,
        /** Written in the background while the task went on: the latest messages above it are still sent as they were. */
        val keptAfter: Boolean = false,
    ) : ChatItem
    data class ToolCall(override val key: String, val name: String, val argumentsJson: String, val result: Part.ToolResult?) : ChatItem

    /**
     * What the model showed of its reasoning for one step. [inSteps] when that step went on to call
     * tools (it sits in the steps card); otherwise it sits just above the reply.
     */
    data class Thought(override val key: String, val text: String, val durationMs: Long, val inSteps: Boolean) : ChatItem

    /** A plan the agent proposed (plan_propose), with what became of it. */
    data class Plan(
        override val key: String,
        val plan: ProposedPlan,
        val status: PlanStatus,
        /** The model that proposed it, from its reply (docs/design/plan-run.md). */
        val plannedBy: dev.locus.core.model.ModelRef? = null,
        /** Set once approved and run on another model than [plannedBy]: the card says "ran on …". */
        val ranOn: dev.locus.core.model.ModelRef? = null,
    ) : ChatItem

    /**
     * A workspace file the agent handed to the user (send_file), shown as a file card at the end of
     * its turn. [file] is what's on disk now; null once the file was moved or deleted.
     */
    data class SentFile(override val key: String, val path: String, val note: String?, val file: SentFileInfo? = null) : ChatItem

    /**
     * A provider the agent drafted (provider_draft), shown as a card at the end of its turn that links to
     * the review in Settings → Models (docs/design/provider-drafts.md). [name] and [host] are what the call asked for.
     */
    data class ProviderDraft(override val key: String, val name: String, val host: String) : ChatItem

    /**
     * A build or test command the agent ran (see [dev.locus.core.model.Verification]): pass or fail at a
     * glance, with the raw output one tap away. [call] is the run_command call it came from.
     */
    data class Verification(override val key: String, val call: ToolCall, val outcome: dev.locus.core.model.Verification.Outcome) : ChatItem

    /** The workspace files a turn changed, at the end of the turn: counts, diffs and undo. [turnId] keys the turn. */
    data class Changes(
        override val key: String,
        val turnId: String,
        val files: List<dev.locus.core.data.repository.TrackedChange>,
        /** The turn's commands whose changes weren't tracked, and why (docs/design/shell-snapshots.md). */
        val notes: List<dev.locus.core.data.repository.ShellNote> = emptyList(),
    ) : ChatItem

    /**
     * A finished task's receipt, under its last turn (see docs/design/task-receipt.md). UI only; it's
     * built from stored data and never reaches the model. [attached] when its turn's reply carries it
     * ([Assistant.receipt]): the transcript then shows nothing more for it, only exports and links use it.
     * Otherwise (failed, stopped, paused, or no reply) it's a compact status line.
     */
    data class Receipt(override val key: String, val receipt: dev.locus.core.model.TaskReceipt, val attached: Boolean = false) : ChatItem {
        /** The changes card it links to (the first turn that changed files). */
        val changesKey: String? get() = receipt.changeTurns.firstOrNull()?.let { "$it:changes" }

        /** The verification card it links to: the first failing check, else the first. */
        val checkKey: String? get() = (receipt.checks.firstOrNull { !it.confirmed } ?: receipt.checks.firstOrNull())?.let { "${it.messageId}:${it.callId}" }
    }
}

/**
 * Where a turn sits among its alternatives. [from] is the message the turn answers (a user message or
 * checkpoint): regenerating runs from there. [branch] is null while the turn has no alternatives.
 */
data class TurnBranch(val from: String, val branch: Branch?, val last: Boolean)

/** A sent file as it is on disk now. */
data class SentFileInfo(val name: String, val size: Long, val absolutePath: String, val mimeType: String, val relativePath: String)

enum class PlanStatus {
    /** The latest thing in the chat: waiting for Approve / Edit / Cancel. */
    Waiting,
    Approved,

    /** The user replied with something else (changes, or a new request). */
    Answered,
}

/**
 * Tokens for one turn (a user message up to the next): the last request's prompt size, and the
 * output and cache reads summed over every request the turn made.
 */
data class TurnUsage(val lastInput: Int, val output: Long, val input: Long, val cacheRead: Long)

/** A provider as the chat header shows it: badge, name and model. */
data class ChatProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String,
    val onDevice: Boolean,
    val contextWindow: Int? = null,
    /** Whether the composer's effort control applies (Anthropic, OpenAI Responses, Chat Completions on hosts that take one). */
    val supportsEffort: Boolean = false,
    /** The provider's own effort setting, shown as the default: its saved level, else the model's own. */
    val defaultEffort: Effort = Effort.HIGH,
    /** How the default reads in the effort sheet, e.g. "Medium, the model's own default." */
    val defaultEffortNote: String = "",
    val format: dev.locus.core.model.ApiFormat = dev.locus.core.model.ApiFormat.OPENAI_CHAT,
)

/** The composer's per-chat settings. */
data class ChatControls(
    /** The model this chat uses (the provider's, or the chat's own choice). */
    val model: String = "",
    /** An on-device [model]'s name from its list ("Qwen3.5 0.8B"), as the model sheet shows it; null to shorten the id ([onDeviceModelName]). */
    val modelName: String? = null,
    val modelOverridden: Boolean = false,
    val effort: Effort = Effort.HIGH,
    val effortOverridden: Boolean = false,
    val planMode: Boolean = false,
    val disabledTools: Set<String> = emptySet(),
    /** The task budget from Settings, used when the chat has none of its own. */
    val defaultBudget: TaskBudget = TaskBudget.OFF,
    /** Why the cost limit can't apply to this chat's model (no prices known), or null when it can. */
    val costNote: UiText? = null,
    /** The chat declares no tools: it started on a model that can't use them ([dev.locus.core.model.Conversation.chatOnly]). */
    val chatOnly: Boolean = false,
    /** Nothing has been sent yet, so [chatOnly] still follows the model picked. */
    val empty: Boolean = true,
    /**
     * A temporary chat ([dev.locus.core.model.Conversation.temporary]): in a chat, fixed since it was
     * created; on home, the switch for the chat the ask bar starts next.
     */
    val temporary: Boolean = false,
    /**
     * Compare models (docs/design/compare-models.md): the second model the next message is also sent to, or
     * null for a normal send. Picked in the composer's options; one send uses it up.
     */
    val compare: CompareChoice? = null,
    /**
     * Plan mode's "Run with" (docs/design/plan-run.md): the model the waiting plan runs on once approved, or null
     * for this chat's own model (the default). Picked on the plan card; approving uses it up.
     */
    val planRun: CompareChoice? = null,
) {
    /** Tool groups and connectors switched off, for the tools chip's count (the mode and budget entries share the set). */
    val disabledCount: Int get() = disabledTools.count { !TaskBudget.isBudgetKey(it) && !dev.locus.core.model.ChatMode.isModeKey(it) }

    /** Read-only, Workspace or Full; kept in the same per-chat set as the switched-off tools. */
    val mode: dev.locus.core.model.ChatMode get() = dev.locus.core.model.ChatMode.of(disabledTools)

    /** The chat's own task budget, or null when it uses [defaultBudget]. */
    val ownBudget: TaskBudget? get() = TaskBudget.overrideIn(disabledTools)

    /** The budget this chat's next task runs with. */
    val budget: TaskBudget get() = ownBudget ?: defaultBudget
}

/**
 * Why a cost limit can't apply to [model] on [provider], or null when its prices are known: the
 * models.dev catalogue is off, hasn't loaded, or lists no price for it.
 */
internal fun costNote(s: dev.locus.core.model.AppSettings, provider: dev.locus.core.model.ProviderConfig?, model: String, catalog: ModelCatalogIndex?): UiText? = when {
    provider == null -> null
    !s.modelCatalog -> UiText.Res(R.string.chat_budget_cost_off)
    catalog == null -> UiText.Res(R.string.chat_budget_cost_not_loaded)
    catalog.lookup(provider.baseUrl, provider.format, model)?.price == null -> UiText.Res(R.string.chat_budget_cost_no_price, model)
    else -> null
}

/** The Settings page [costNote] sends the user to: only "turn on model details" has one. */
internal fun costNoteDestination(note: UiText?): dev.locus.core.model.SettingsDestination? =
    dev.locus.core.model.SettingsDestination.Models.takeIf { note == UiText.Res(R.string.chat_budget_cost_off) }

/** A connector the tools menu can switch off for this chat. */
data class ChatConnector(val id: String, val name: String, val mcp: Boolean)

/** What the model sheet lists besides the providers: their models, favourites, recents and catalogue facts. */
data class ModelPickerData(
    val lists: Map<String, ModelList> = emptyMap(),
    val favorites: List<ModelRef> = emptyList(),
    val recents: List<ModelRef> = emptyList(),
    /** Whether the models.dev catalogue is switched on (it may not have arrived yet). */
    val catalogOn: Boolean = false,
    val catalog: ModelCatalogIndex? = null,
    /** What this chat needs from a model ([chatNeeds]); the sheet marks models that can't serve it. Null outside a chat. */
    val needs: dev.locus.core.llm.ModelRequirements? = null,
    /** Settings → Models → Backup models, offered (after favourites and recents) when the chat's model can't take a message. */
    val backups: List<ModelRef> = emptyList(),
    /** Each provider's "your models" as the sheet uses it ([dev.locus.core.model.PickerModels.view]; docs/design/model-picker.md). */
    val yours: Map<String, dev.locus.core.model.PickerChoice> = emptyMap(),
)

/** Each provider's "your models" for the sheet, from the settings and the lists loaded so far. */
internal fun pickerChoices(s: dev.locus.core.model.AppSettings, lists: Map<String, ModelList>): Map<String, dev.locus.core.model.PickerChoice> =
    s.providers.associate { p -> p.id to dev.locus.core.model.PickerModels.view(s, p, (lists[p.id] as? ModelList.Loaded)?.ids) }

/** Token accounting for one chat: how full the context is now, and what all its requests used. */
data class ChatTokens(
    /** Prompt + output of the latest request: how much of the context window is in use. */
    val context: Int = 0,
    val window: Int? = null,
    val requests: Int = 0,
    val totalInput: Long = 0,
    val totalOutput: Long = 0,
    val totalCached: Long = 0,
    val totalCacheWritten: Long = 0,
    /** The latest requests' cache use, oldest first, so cache hits can be checked step by step. */
    val recentSteps: List<StepCache> = emptyList(),
) {
    val fraction: Float? get() = window?.takeIf { it > 0 }?.let { (context.toFloat() / it).coerceIn(0f, 1f) }
}

data class ChatUiState(
    val title: String = "",
    /** When the chat started (epoch ms), for exports. */
    val createdAt: Long = 0,
    val provider: ChatProvider? = null,
    val providers: List<ChatProvider> = emptyList(),
    val items: List<ChatItem> = emptyList(),
    /** [items] as the transcript list shows them: steps grouped into cards. */
    val rows: List<TranscriptRow> = emptyList(),
    /** Run state without [RunState.streamingText]; that streams separately ([ChatViewModel.streamingText]). */
    val run: RunState = RunState(),
    val loading: Boolean = true,
    /** Set while the agent waits for the user to do something in the browser. */
    val browserHandoff: String? = null,
    /** Files picked in the composer, already copied into the workspace, waiting to be sent. */
    val pendingAttachments: List<Part.Attachment> = emptyList(),
    /** The element picked in the browser for the next message (docs/design/browser.md, "Element picker"); null for none. */
    val pendingPick: dev.locus.core.browser.PickedElement? = null,
    val tokens: ChatTokens = ChatTokens(),
    /** Whether the agent's browser has a page to show in the live panel. */
    val browserHasPage: Boolean = false,
    /** The browser's current page, for the live panel's header. */
    val browserTitle: String = "",
    val browserUrl: String = "",
    val controls: ChatControls = ChatControls(),
    val connectors: List<ChatConnector> = emptyList(),
    /** The checklist of the current turn (latest todo_write), or null when it has none. */
    val todos: List<TodoItem>? = null,
    val picker: ModelPickerData = ModelPickerData(),
    /** Settings → Voice: read-aloud speed and voice mode (docs/design/voice-mode.md). */
    val voice: dev.locus.core.model.VoiceSettings = dev.locus.core.model.VoiceSettings(),
    /** Links in replies: what the chat has read and the hosts the user named or set up ([LinkContext]). */
    val links: LinkContext = LinkContext(outsideContent = false),
    /** Each message's Rewind here and Summarise from here, by message id (docs/design/rewind.md). */
    val messageActions: Map<String, MessageActions> = emptyMap(),
    /** A message that continues the chat's last one on another branch (after a rewind), to show the later messages; null when none. */
    val laterBranch: String? = null,
    /** The summary the model hasn't read yet (the chat's last message is a checkpoint): it can still be edited. */
    val editableCheckpoint: String? = null,
    /**
     * Where this chat was imported from (docs/design/import-chats.md): a read-only archive with no composer,
     * no regenerate, edit or fork, and "Continue in Locus" instead. Null for Locus's own chats.
     */
    val importedFrom: dev.locus.core.model.ChatImportSource? = null,
) {
    val pendingApproval: ApprovalRequest? get() = run.pendingApproval

    /** The agent's open question (`ask_user`) in this chat, oldest first. */
    val pendingQuestion: dev.locus.core.agent.tools.UserQuestion? get() = run.pendingQuestion
}

/** How long typing pauses before the composer's draft is written to disk (#319). */
private const val DRAFT_WRITE_DELAY_MS = 500L

@HiltViewModel(assistedFactory = ChatViewModel.Factory::class)
class ChatViewModel @AssistedInject constructor(
    @Assisted private val conversationId: String,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val directory: ModelDirectory,
    private val runner: AgentRunner,
    val browser: AgentBrowser,
    private val workspace: WorkspaceRepository,
    private val library: LibraryRepository,
    private val files: dev.locus.core.agent.tools.Workspace,
    private val onDevice: dev.locus.core.ondevice.OnDeviceEngines,
    private val sentRequests: dev.locus.core.data.agent.SentRequests,
    private val sideQuestions: dev.locus.core.data.agent.SideQuestions,
    private val changes: dev.locus.core.data.repository.ChangeRepository,
    @param:dev.locus.core.data.di.DefaultDispatcher private val compute: kotlinx.coroutines.CoroutineDispatcher,
    private val receipts: dev.locus.core.data.repository.TaskReceiptRepository,
    /** Projects, for the header chip and moving an empty chat; null in tests that don't need them. */
    private val projectRepository: dev.locus.core.data.repository.ProjectRepository? = null,
    /** At critical heat, running Linux services to suggest stopping; null in tests that don't need it. */
    private val linuxHeat: dev.locus.core.data.device.LinuxHeatAdvice? = null,
    /** Remote execution, for the "Running on build-server" chip; null in tests that don't need it. */
    private val remoteExecution: dev.locus.core.data.remote.RemoteExecution? = null,
    /** Deletes a temporary chat once this screen is left (docs/design/temporary-chats.md); null in tests that don't need it. */
    private val temporaryChats: dev.locus.core.data.repository.TemporaryChats? = null,
    /** Marks a scheduled run's result read once its chat is opened (docs/design/needs-you.md); null in tests that don't need it. */
    private val tasks: dev.locus.core.data.tasks.TaskRepository? = null,
    /** Each chat's unsent composer text, kept when the chat is left (#319); null in tests that don't need it. */
    private val drafts: dev.locus.core.data.repository.ChatDrafts? = null,
) : ViewModel() {
    /** Services to suggest stopping while the phone is critically hot (never stopped without the user). */
    val heatServices: StateFlow<List<String>> = linuxHeat?.suggestion ?: MutableStateFlow(emptyList())

    fun stopServicesForHeat() = linuxHeat?.stopAll()

    /** Where this chat's provider drafts stand, for their cards (docs/design/provider-drafts.md). */
    val providerDrafts: StateFlow<ProviderDraftStatus> = settings.settings
        .map { s -> ProviderDraftStatus.of(s, conversationId) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ProviderDraftStatus())

    private val _forgottenMemory = MutableStateFlow<Set<dev.locus.core.agent.home.MemoryRef>>(emptySet())

    /** Memory topics this chat read that are no longer saved (forgotten here, in Library or elsewhere). */
    val forgottenMemory: StateFlow<Set<dev.locus.core.agent.home.MemoryRef>> = _forgottenMemory

    /** Forget, from the steps card: the topic goes from the memory this chat uses. The transcript is unchanged. */
    fun forgetMemoryRead(ref: dev.locus.core.agent.home.MemoryRef) {
        viewModelScope.launch {
            library.forgetMemoryRead(ref, projectRepository?.scopeOf(conversations.get(conversationId)))
            _forgottenMemory.update { it + ref }
        }
    }

    /** Marks which of [refs] (a steps card's topics) are no longer saved, so the card says so instead of offering Forget. */
    fun checkMemoryReads(refs: List<dev.locus.core.agent.home.MemoryRef>) {
        viewModelScope.launch {
            val saved = library.memoryStillSaved(refs, projectRepository?.scopeOf(conversations.get(conversationId)))
            val gone = refs.toSet() - saved
            _forgottenMemory.update { (it - saved) + gone }
        }
    }

    fun dismissHeatServices() = linuxHeat?.dismiss()

    /** This chat is on screen: the full-screen browser shows its tabs (each chat has its own browser). */
    fun focusBrowser() = browser.focus(conversationId)

    /** The machine this chat's project runs its commands on, or null on the phone (docs/design/remote-execution.md). */
    val remoteInfo: StateFlow<ChatRemoteInfo?> = kotlinx.coroutines.flow.combine(
        conversations.observe(conversationId),
        settings.settings,
        remoteExecution?.activity ?: kotlinx.coroutines.flow.flowOf(emptyMap()),
    ) { chat, s, activity ->
        val projectId = chat?.projectId ?: return@combine null
        val linked = s.projectRemotes[projectId] ?: return@combine null
        val alias = s.sshHosts.firstOrNull { it.id == linked.hostId }?.alias?.let(UiText::Plain) ?: UiText.Res(R.string.chat_remote_removed_machine)
        ChatRemoteInfo(projectId, alias, linked.folder, activity[projectId])
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), null)

    /** This chat's project and the others it could move to or continue in (docs/design/projects.md). */
    val projectInfo: StateFlow<ChatProjectInfo> = kotlinx.coroutines.flow.combine(
        conversations.observe(conversationId),
        projectRepository?.all ?: kotlinx.coroutines.flow.flowOf(emptyList()),
    ) { chat, all -> ChatProjectInfo(all.firstOrNull { it.id == chat?.projectId }, all) }
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.WhileSubscribed(5_000), ChatProjectInfo())

    /** Moves this chat into [projectId] (null: out of projects). Only works before its first message. */
    fun moveToProject(projectId: String?) = viewModelScope.launch {
        if (!conversations.moveToProject(conversationId, projectId)) {
            _notice.value = UiText.Res(R.string.chat_project_already_started)
            return@launch
        }
        // Files attached before the move now go to a chat rooted elsewhere: brought into its folder.
        val scope = projectRepository?.scopeOf(conversations.get(conversationId))
        val placed = pending.value.associateWith { runCatching { workspace.attachmentFor(it, scope) }.getOrDefault(it) }
        pending.update { list -> list.map { placed[it] ?: it } }
    }

    /** Starts a chat in [projectId] that picks up from this one, through chat_history_read. */
    fun continueInProject(projectId: String, onCreated: (id: String, draft: String) -> Unit) = viewModelScope.launch {
        val title = conversations.get(conversationId)?.title.orEmpty()
        val chat = conversations.create(null, projectId)
        onCreated(chat.id, "Continue from our earlier chat “$title” (id $conversationId): read it with chat_history_read first.")
    }

    /**
     * "Continue in Locus" on an imported archive: a new chat on the default model, opened with [draft]
     * (which names this chat's id) in its composer for the user to send. The agent there reads the archive
     * with chat_history_read, as outside content, so nothing imported is replayed into a request.
     */
    fun continueImported(onCreated: (id: String) -> Unit) = viewModelScope.launch {
        if (!dev.locus.core.model.ImportedChats.isImported(conversationId)) return@launch
        onCreated(conversations.create(settings.current().defaultProviderId).id)
    }

    private val _notice = MutableStateFlow<UiText?>(null)

    /** A one-off note about a project change that couldn't be made. */
    val projectNotice: StateFlow<UiText?> = _notice

    fun dismissProjectNotice() { _notice.value = null }

    @AssistedFactory
    interface Factory {
        fun create(conversationId: String): ChatViewModel
    }

    private val _sent = MutableStateFlow<SentState?>(null)

    /** The "What was sent" sheet: null when closed. */
    val sent: StateFlow<SentState?> = _sent

    /** Opens "What was sent" for the request behind reply [replyId], or the chat's latest request when null. */
    fun showSent(replyId: String?) {
        _sent.value = SentState.Loading
        viewModelScope.launch {
            val view = runCatching { sentRequests.view(conversationId, replyId) }.getOrNull()
            // Closed while it was loading: stay closed.
            if (_sent.value == SentState.Loading) _sent.value = view?.let { SentState.Ready(it) } ?: SentState.Missing
        }
    }

    /** Whether "What was sent" can show the request behind reply [replyId]: it's kept in memory only, for recent requests. */
    fun sentKept(replyId: String): Boolean = sentRequests.hasReply(conversationId, replyId)

    fun hideSent() {
        _sent.value = null
    }

    private val pending = MutableStateFlow<List<Part.Attachment>>(emptyList())

    /** Compare models: the second model the next message also goes to; null for a normal send. In memory only. */
    private val compareWith = MutableStateFlow<ModelRef?>(null)

    /**
     * Plan mode's "Run with" (docs/design/plan-run.md): the model the waiting plan runs on once approved; null for
     * this chat's own. In memory only: after a restart the plan runs on the chat's model unless picked again.
     */
    private val planRunWith = MutableStateFlow<ModelRef?>(null)

    /** Picks the second model for the next send (Compare models), or none with null. */
    fun setCompare(ref: ModelRef?) {
        compareWith.value = ref
    }

    private val _compareConfirm = MutableStateFlow<CompareConfirm?>(null)

    /** A Compare send waiting for the user's OK on its estimate; null when none. */
    internal val compareConfirm: StateFlow<CompareConfirm?> = _compareConfirm

    private val compareConfirmed = settings.settings.map { it.compareConfirmed }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /**
     * Sends [text] to the chat's model and to [other] as two sibling answers (docs/design/compare-models.md),
     * asking first the first time, or when the estimate is over [dev.locus.core.model.ModelCompare.CONFIRM_ABOVE_USD].
     */
    private fun compareOrConfirm(text: String, other: ModelRef) {
        val state = uiState.value
        val provider = state.provider
        if (provider == null) {
            runner.send(conversationId, text, pending.value, takePick())
            pending.value = emptyList()
            return
        }
        val chat = ModelRef(provider.id, provider.model)
        val lists = state.picker.lists
        val estimate = compareEstimate(state.providers, state.picker.catalog, state.tokens.context, text, pending.value, chat, other)
        val confirm = CompareConfirm(
            text, pending.value, CompareChoice(chat, compareTitle(chat, lists)), CompareChoice(other, compareTitle(other, lists)), estimate,
            first = !compareConfirmed.value,
        )
        if (dev.locus.core.model.ModelCompare.needsConfirm(compareConfirmed.value, estimate)) {
            _compareConfirm.value = confirm
            return
        }
        startCompare(confirm)
    }

    /** The user said yes to the comparison's estimate: it's sent, and later ones ask only when they cost more. */
    fun confirmCompare() {
        val c = _compareConfirm.value ?: return
        _compareConfirm.value = null
        viewModelScope.launch { settings.setCompareConfirmed() }
        startCompare(c)
    }

    /** Not now: nothing is sent; the screen puts the text back in the composer, and the second model stays picked. */
    fun dismissCompareConfirm() {
        _compareConfirm.value = null
    }

    private fun startCompare(c: CompareConfirm) {
        val picked = takePick()
        val started = runner.sendCompare(conversationId, c.text, c.attachments, c.other.ref, picked = picked, onSent = { userId ->
            settings.recordCompare(dev.locus.core.model.CompareTurn(conversationId, userId, c.chat.ref, c.other.ref))
        })
        if (started) {
            pending.value = emptyList()
            // One send uses the comparison up: the next message goes to the chat's model alone.
            compareWith.value = null
        } else {
            // A turn started in between: the message joins it like any other, and Compare stays picked.
            runner.send(conversationId, c.text, c.attachments, picked)
            pending.value = emptyList()
        }
    }

    /**
     * "Keep this one" under an answer of a Compare turn: it's the chat's continuation (the shown branch already
     * is), and Insights → Your picks counts it for [kept]. Kept on the phone only.
     */
    fun keepAnswer(userMessageId: String, kept: ModelRef) {
        viewModelScope.launch { settings.keepCompare(conversationId, userMessageId, kept) }
    }

    init {
        // The saved catalogue, when it's on, so the budget sheet knows whether this model's prices are known.
        viewModelScope.launch { directory.index() }
        // While this screen is open, a temporary chat isn't deleted.
        temporaryChats?.opened(conversationId)
        // A scheduled run's chat, opened any way: its result in Needs you counts as read.
        tasks?.let { t -> viewModelScope.launch { runCatching { t.markSeenForChat(conversationId) } } }
    }

    override fun onCleared() {
        // The last keystrokes before leaving are kept, whatever the debounce was waiting for.
        draftWrite?.cancel()
        lastDraft?.let { drafts?.set(conversationId, it, inMemory = !draftOnDisk) }
        // Leaving a temporary chat deletes it (once a running task ends); other chats are untouched.
        if (conversationTemporary) drafts?.clear(conversationId)
        temporaryChats?.left(conversationId)
        super.onCleared()
    }

    // ---- The composer's draft (#319) ----------------------------------------------------------------

    /** The text left unsent in this chat's composer last time; empty when none. */
    val savedDraft: String get() = drafts?.get(conversationId).orEmpty()

    /** Whether this chat's draft may go to disk: known not to be a temporary chat (which keeps nothing). */
    @Volatile private var draftOnDisk = false
    @Volatile private var conversationTemporary = false
    private var lastDraft: String? = null
    private var draftWrite: kotlinx.coroutines.Job? = null

    init {
        drafts?.let {
            viewModelScope.launch {
                val temporary = conversations.get(conversationId)?.temporary == true
                conversationTemporary = temporary
                draftOnDisk = !temporary
            }
        }
    }

    /**
     * The composer's unsent text changed to [text] (the draft, not a message being edited). Kept in memory at once,
     * so the chat list shows it, and written after typing pauses; blank drops it.
     */
    fun setDraft(text: String) {
        val drafts = drafts ?: return
        if (text == lastDraft) return
        lastDraft = text
        drafts.set(conversationId, text, inMemory = true)
        draftWrite?.cancel()
        draftWrite = viewModelScope.launch {
            kotlinx.coroutines.delay(DRAFT_WRITE_DELAY_MS)
            drafts.set(conversationId, text, inMemory = !draftOnDisk)
        }
    }

    private val runState = runner.states.map { it[conversationId] ?: RunState() }

    /**
     * The streamed reply so far, apart from [uiState]: it changes many times a second, and only the live
     * bubble reads it, so the rest of the screen doesn't recompose (or re-derive the transcript) per delta.
     */
    val streamingText: StateFlow<String> = runState.map { it.streamingText }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** The live reasoning, apart from [uiState] for the same reason as [streamingText]. */
    val reasoningText: StateFlow<String> = runState.map { it.reasoning }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** Keep unchanged items and rows the same instances across emissions, so Compose skips them (see [InstanceKeeper]). */
    private val itemKeeper = InstanceKeeper<ChatItem> { it.key }
    private val rowKeeper = InstanceKeeper<TranscriptRow> { it.key }

    /** Whether the chat's provider runs on the device: its replies get a speed line ([withSpeeds]). */
    private val onDeviceChat = combine(conversations.observe(conversationId), settings.settings) { conversation, s ->
        s.provider(conversation?.providerId)?.format == dev.locus.core.model.ApiFormat.ON_DEVICE
    }.distinctUntilChanged()

    /**
     * Transcript rows and token totals depend only on the saved messages (and recent on-device speeds);
     * derived once per change of this chat, off the main thread. See docs/design/transcript-reads.md.
     */
    private val transcript = combine(
        conversations.observeThread(conversationId),
        // Both re-emit on writes to their tables from any chat; equal results change nothing here.
        // With the notes about commands whose changes weren't tracked (docs/design/shell-snapshots.md).
        combine(changes.observe(conversationId).distinctUntilChanged(), changes.observeNotes(conversationId), ::Pair),
        receipts.inputs(conversationId).distinctUntilChanged(),
        // With recent on-device reply speeds, which live in memory only; only an on-device chat follows them.
        onDeviceSpeeds(onDeviceChat, onDevice.recentTurns),
    ) { thread, (changed, shellNotes), inputs, (onDeviceProvider, speeds) ->
        val receiptList = inputs.receipts(thread.messages, changed)
        // A project chat's sent files live in its folder, as send_file resolved them (ChatScope).
        val scope = projectRepository?.scopeOf(conversations.get(conversationId))
        val built = toItems(thread.messages, thread.branches, changed.groupBy { it.turnId }, receiptList, scope, shellNotes)
            .markOutsideContent(dev.locus.core.agent.LinkGuard.repliesAfterOutsideContent(thread.messages))
        val items = itemKeeper.keep(if (onDeviceProvider) built.withSpeeds(speeds) else built)
        Transcript(
            items,
            rowKeeper.keep(groupSteps(items)),
            tokens(thread.messages, window = null),
            currentTodos(thread.messages),
            chatNeeds(thread.messages),
            outsideContent = dev.locus.core.agent.Taint.sourcesIn(thread.messages).isNotEmpty(),
            typedHosts = dev.locus.core.agent.LinkGuard.namedHosts(thread.messages, emptyList()),
            actions = messageActions(thread.messages, dev.locus.core.agent.Compaction.modelContext(thread.messages)),
            continuation = thread.continuation,
            editableCheckpoint = thread.messages.lastOrNull()?.takeIf { m -> m.parts.any { it is Part.Checkpoint } }?.id,
        )
        // The screen shows the latest transcript only; a queue of whole transcripts behind a busy run just holds memory.
    }.flowOn(compute).conflate()

    /** Whether change [id] can be undone, and whether its file changed since; asked before confirming. */
    suspend fun checkUndo(id: Long): dev.locus.core.data.repository.UndoCheck = changes.check(id)

    /** [checkUndo] for a whole turn ("Undo all"). */
    suspend fun checkUndoTurn(turnId: String): dev.locus.core.data.repository.UndoCheck = changes.checkTurn(conversationId, turnId)

    /**
     * Undoes changes [ids] (one file) or, with [turnId], every change of that turn still standing. The
     * agent is told before its next request, and must read those files again before changing them.
     */
    fun undo(ids: List<Long> = emptyList(), turnId: String? = null) {
        viewModelScope.launch {
            val paths = runCatching { if (turnId != null) changes.undoTurn(conversationId, turnId) else changes.undo(ids) }.getOrDefault(emptyList())
            runner.noteUndo(conversationId, paths)
        }
    }

    val uiState: StateFlow<ChatUiState> = combine(
        conversations.observe(conversationId),
        transcript,
        // Without the streamed text, so this only emits when something other than the text changes.
        runState.map { it.copy(streamingText = "", reasoning = "") }.distinctUntilChanged(),
        settings.settings,
        combine(
            // Only what the chat shows of its browser: a page load's progress ticks change nothing here.
            browser.stateOf(conversationId).forChat(),
            combine(pending, compareWith, planRunWith, browser.attachedPicks) { p, cmp, run, picks -> ExtrasInputs(p, cmp, run, picks[conversationId]?.element) },
            directory.lists, directory.catalog, library.library,
        ) { b, i, m, cat, lib ->
            Extras(
                b, i.pending, m, i.compareWith, cat, lib.connectors.filterNot { it.draft }.map { ChatConnector(it.connector.id, it.connector.name, it.connector.kind == "mcp") },
                connectorAddresses = lib.connectors.filterNot { it.draft }.map { it.connector.baseUrl },
                planRun = i.planRun,
                picked = i.picked,
            )
        },
    ) { conversation, transcript, run, s, extras ->
        val (items, rows, tokens, todos, savedNeeds) = transcript
        val browserState = extras.browser
        val attachments = extras.pending
        val provider = s.provider(conversation?.providerId)
        // The same rule the runner uses for requests, so header, sheet and requests agree.
        val model = provider?.effectiveModel(conversation?.modelOverride).orEmpty()
        ChatUiState(
            title = conversation?.title.orEmpty(),
            createdAt = conversation?.createdAt ?: 0,
            // A chat-chosen model's window isn't known; better no ring than a wrong one.
            tokens = tokens.copy(window = provider?.contextWindow?.takeIf { model == provider.model }),
            provider = provider?.let(::chatProvider)?.copy(model = model),
            providers = s.providers.map(::chatProvider),
            controls = ChatControls(
                model = model,
                modelName = onDeviceModelName(provider?.let(::chatProvider), model, extras.models),
                modelOverridden = provider != null && model != provider.model,
                effort = conversation?.effort ?: provider?.let { Effort.ofProvider(it.effort, it.format, it.baseUrl, model) } ?: Effort.HIGH,
                effortOverridden = conversation?.effort != null,
                planMode = conversation?.planMode == true,
                disabledTools = conversation?.disabledTools.orEmpty(),
                defaultBudget = s.taskBudget,
                costNote = costNote(s, provider, model, extras.catalog.takeIf { s.modelCatalog }),
                chatOnly = conversation?.chatOnly == true,
                empty = items.isEmpty(),
                temporary = conversation?.temporary == true,
                compare = extras.compare?.let { CompareChoice(it, compareTitle(it, extras.models)) },
                planRun = extras.planRun?.let { CompareChoice(it, compareTitle(it, extras.models)) },
            ),
            connectors = extras.connectors,
            todos = todos,
            picker = ModelPickerData(
                extras.models, s.favoriteModels, s.recentModels, s.modelCatalog, extras.catalog.takeIf { s.modelCatalog },
                // A chat-only chat declares no tools, so any model can take it as far as tools go.
                needs = savedNeeds.withComposer(attachments, conversation?.effort).let { if (conversation?.chatOnly == true) it.copy(tools = false) else it },
                backups = s.fallbackModels,
                yours = pickerChoices(s, extras.models),
            ),
            items = items.markWaitingPlan(waiting = !run.running).markCompare(conversationId, s.compareTurns),
            rows = rows.markWaitingPlanRows(waiting = !run.running).markCompareRows(conversationId, s.compareTurns),
            run = run,
            loading = false,
            browserHandoff = browserState.handoffReason.takeIf { run.running },
            pendingAttachments = attachments,
            pendingPick = extras.picked,
            browserHasPage = browserState.hasPage,
            browserTitle = browserState.title,
            browserUrl = browserState.url,
            voice = s.voice,
            messageActions = transcript.actions,
            laterBranch = transcript.continuation,
            editableCheckpoint = transcript.editableCheckpoint,
            importedFrom = dev.locus.core.model.ImportedChats.sourceOf(conversationId),
            links = LinkContext(
                outsideContent = transcript.outsideContent,
                // Hosts the user typed in this chat, plus model providers and connectors they set up: taint's trusted hosts.
                namedHosts = transcript.typedHosts + dev.locus.core.agent.LinkGuard.namedHosts(emptyList(), s.providers.map { it.baseUrl } + extras.connectorAddresses),
            ),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatUiState())

    fun send(text: String) {
        // While the agent waits on a question, a typed message is the answer (attachments stay for later).
        val question = runner.states.value[conversationId]?.pendingQuestion
        // If the question closed meanwhile (answered elsewhere, timed out, the run stopped), the text is sent as a
        // normal message instead of being dropped (#339).
        if (question != null && text.isNotBlank() &&
            runner.answerQuestion(question.callId, dev.locus.core.agent.tools.QuestionAnswer(text = text))
        ) {
            return
        }
        // When the chat's model is known not to take this message (images without vision, a context past its
        // window), say so before sending instead of letting the request fail (docs/design/model-capabilities.md).
        warningFor(uiState.value, text)?.let {
            _sendWarning.value = it
            return
        }
        // An on-device reply while the phone is hot or in battery saver: ask first (docs/design/battery-thermal.md).
        heatHoldFor(uiState.value, text)?.let {
            _heatHold.value = it
            return
        }
        sendNow(text)
    }

    private val power = settings.settings.map { it.power }
        .stateIn(viewModelScope, SharingStarted.Eagerly, dev.locus.core.model.PowerSettings())

    /** The user chose for this chat while the phone stays hot or in battery saver; asked again once it's back to normal. */
    private var heatAnswered = false

    private val _heatHold = MutableStateFlow<HeatHold?>(null)

    /** A message held before an on-device reply because the phone is hot or in battery saver; null when none. */
    internal val heatHold: StateFlow<HeatHold?> = _heatHold

    private fun heatHoldFor(state: ChatUiState, text: String): HeatHold? {
        if (state.provider?.onDevice != true) return null
        val conditions = onDevice.conditions
        val warning = dev.locus.core.model.PowerPolicy.localWarning(
            conditions.state.value, power.value, conditions.headroom(),
            onGpu = onDevice.status.value.backend?.let { it == dev.locus.core.ondevice.Accelerator.GPU },
        )
        if (warning == null) {
            heatAnswered = false
            return null
        }
        if (heatAnswered || onDevice.lightMode.value) return null
        return HeatHold(warning, text)
    }

    /** Light mode on (until the phone is back to normal), then sends the held message. */
    fun sendLight() {
        val hold = _heatHold.value ?: return
        _heatHold.value = null
        heatAnswered = true
        onDevice.setLightMode(true)
        sendNow(hold.text)
    }

    /** Sends the held message as it is. */
    fun sendDespiteHeat() {
        val hold = _heatHold.value ?: return
        _heatHold.value = null
        heatAnswered = true
        sendNow(hold.text)
    }

    /** Not now: nothing is sent; the screen puts the text back in the composer. */
    fun dismissHeatHold() {
        _heatHold.value = null
    }

    /** Runs this chat's side jobs held for heat or battery saver now. */
    fun runDeferredNow() = runner.runDeferredNow(conversationId)

    private fun sendNow(text: String) {
        // Compare models: two answers to this message, when the chat is free (a running task takes it as usual).
        compareWith.value?.let { other ->
            if (runner.states.value[conversationId]?.running != true) return compareOrConfirm(text, other)
        }
        // While the agent works, this queues for its next step boundary (steer and queue); see AgentRunner.send.
        runner.send(conversationId, text, pending.value, takePick())
        pending.value = emptyList()
    }

    /** The note for the element attached to this message, taken off the composer (it goes with this send only). */
    private fun takePick(): String? = browser.attachedPicks.value[conversationId]?.note?.also { browser.clearPick(conversationId) }

    /** The composer's ✕ on the picked element: the next message goes without it. */
    fun removePick() = browser.clearPick(conversationId)

    private val _sendWarning = MutableStateFlow<SendWarning?>(null)

    /** The pre-send warning: the chat's model can't take the message the user just sent. Null when none. */
    internal val sendWarning: StateFlow<SendWarning?> = _sendWarning

    /** Sends the held message on the chat's own model anyway. */
    fun sendAnyway() {
        val w = _sendWarning.value ?: return
        _sendWarning.value = null
        sendNow(w.text)
    }

    /** Switches this chat to the suggested model, then sends the held message on it. */
    fun switchAndSend() {
        val w = _sendWarning.value ?: return
        val target = w.suggestion ?: return
        _sendWarning.value = null
        viewModelScope.launch {
            setModel(target.providerId, target.model).join()
            sendNow(w.text)
        }
    }

    /** Closes the warning without sending; the screen puts the text back in the composer. */
    fun dismissSendWarning() {
        _sendWarning.value = null
    }

    private fun warningFor(state: ChatUiState, text: String): SendWarning? {
        val provider = state.provider ?: return null
        val picker = state.picker
        val needs = (picker.needs ?: return null).let { it.copy(contextTokens = it.contextTokens + (text.length + 3) / 4) }
        val byId = state.providers.associateBy { it.id }
        val current = capabilitiesOf(byId[provider.id] ?: provider, provider.model, picker.lists, picker.catalog)
        val refs = (picker.favorites + picker.recents + picker.backups + state.providers.map { ModelRef(it.id, it.model) })
            .distinct()
            .filterNot { it.providerId == provider.id && it.model == provider.model }
        val candidates = refs.mapNotNull { ref ->
            val p = byId[ref.providerId] ?: return@mapNotNull null
            val title = (picker.lists[p.id] as? ModelList.Loaded)?.models?.firstOrNull { it.id == ref.model }?.displayName?.takeIf { it != ref.model }
                ?: picker.catalog?.lookup(p.baseUrl, p.format, ref.model)?.name
                ?: ref.model
            Triple(ref, "$title (${p.name})", capabilitiesOf(p, ref.model, picker.lists, picker.catalog))
        }
        return sendWarning(needs, current, provider.model, candidates, text)
    }

    /**
     * This chat's side questions (`/btw`): answered apart from the chat, never added to it, and never
     * stopping or reaching the running task. Null until the first one.
     */
    val aside: StateFlow<dev.locus.core.data.agent.SideThread?> = sideQuestions.threads.map { it[conversationId] }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** A side question (`/btw <question>`), or `/btw` alone to show the last one again. */
    internal fun askAside(command: SideCommand) = when (command) {
        is SideCommand.Ask -> sideQuestions.ask(conversationId, command.question)
        SideCommand.Reopen -> sideQuestions.reopen(conversationId)
    }

    fun dismissAside() = sideQuestions.dismiss(conversationId)

    fun clearAside() = sideQuestions.clear(conversationId)

    /** Changes a queued message. If it was sent meanwhile, the new text goes as a message of its own, so nothing typed is lost. */
    fun editQueued(id: String, text: String) {
        if (text.isBlank()) return
        if (!runner.editQueued(conversationId, id, text)) runner.send(conversationId, text)
    }

    /** Cancels a queued message before it's sent. */
    fun cancelQueued(id: String) {
        runner.cancelQueued(conversationId, id)
    }

    /** Throws away the messages still queued (after Stop, an error or a restart). */
    fun discardQueued() = runner.discardQueued(conversationId)

    fun attach(uris: List<android.net.Uri>) = viewModelScope.launch {
        // Imported first, then added to what is pending now: reading pending before the (suspending) import
        // wrote back a stale list, bringing back attachments just sent or removed.
        // Into the folder this chat's tools are rooted at (a project chat's own folder), so the path the
        // model is told resolves with its read_file and Linux (docs/design/projects.md, "Attachments").
        val scope = projectRepository?.scopeOf(conversations.get(conversationId))
        val added = uris.mapNotNull { runCatching { workspace.importAttachment(it, scope) }.getOrNull() }
        pending.update { it + added }
    }

    /**
     * What the page looked like at browser call [callId] of this chat ("See the page" on a past step;
     * docs/design/browser.md, "The page as it was"), read from Locus's own record of it. A view for the user
     * only: nothing here goes into the transcript or any request. Without a record, the page's title and
     * address as the step's [result] gave them.
     */
    suspend fun pageAt(callId: String, result: String?): PageView = withContext(Dispatchers.IO) {
        try {
            val pages = browser.pages
            val record = pages.load(conversationId, callId)
            if (record != null) {
                PageView.Kept(record, pages.pictureOf(conversationId, callId)?.takeIf { record.picture })
            } else {
                val header = result?.let(dev.locus.core.browser.BrowserPages::headerOf)
                PageView.NotKept(header?.first?.takeIf { it.isNotBlank() }, header?.second)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            PageView.Failed
        }
    }

    fun removeAttachment(a: Part.Attachment) {
        pending.update { it - a }
    }

    fun stop() = runner.cancel(conversationId)

    fun compactNow() = runner.compactNow(conversationId)

    fun resume() = runner.resume(conversationId)

    /** Uses [model] of [providerId] for this chat; null means that provider's default. */
    fun setModel(providerId: String, model: String?) = viewModelScope.launch {
        val provider = settings.current().providers.firstOrNull { it.id == providerId } ?: return@launch
        conversations.setModel(conversationId, providerId, provider.overrideFor(model))
        settings.recordRecentModel(ModelRef(providerId, model ?: provider.model))
    }

    /** The model sheet opened: list every provider's models (shared, cached) and the catalogue if on. */
    fun prepareModels() = directory.prepare()

    fun toggleFavorite(ref: ModelRef) = viewModelScope.launch { settings.toggleFavoriteModel(ref) }

    /** Adds or removes one of [providerId]'s models in "your models", or lists them all (docs/design/model-picker.md). */
    fun changePickerModels(providerId: String, change: dev.locus.core.model.PickerChange) = viewModelScope.launch {
        settings.changePickerModels(providerId, (directory.lists.value[providerId] as? ModelList.Loaded)?.ids, change)
    }

    /** Retry after [providerId]'s list failed to load. */
    fun reloadModels(providerId: String) = directory.reload(providerId)

    fun enableCatalog() = directory.enableCatalog()

    fun setEffort(effort: Effort?) = viewModelScope.launch { conversations.setEffort(conversationId, effort) }

    fun setPlanMode(on: Boolean) = viewModelScope.launch { conversations.setPlanMode(conversationId, on) }

    /** This chat's own task budget; null goes back to the default from Settings. Applies from the next task. */
    fun setBudget(budget: TaskBudget?) = viewModelScope.launch {
        val current = conversations.get(conversationId)?.disabledTools.orEmpty()
        conversations.setDisabledTools(conversationId, TaskBudget.withOverride(current, budget))
    }

    /** Continue (one more increment) or Stop at a budget pause. */
    fun answerBudget(continueTask: Boolean) = runner.answerBudget(conversationId, continueTask)

    /** Switches a tool group or connector ([ToolGroup.key] / [ToolGroup.connectorKey]) on or off for this chat. */
    fun setToolEnabled(key: String, enabled: Boolean) = viewModelScope.launch {
        val current = conversations.get(conversationId)?.disabledTools.orEmpty()
        conversations.setDisabledTools(conversationId, if (enabled) current - key else current + key)
    }

    /** Read-only, Workspace or Full for this chat; applies from the next tool call, even mid-run. */
    fun setMode(mode: dev.locus.core.model.ChatMode) = viewModelScope.launch {
        val current = conversations.get(conversationId)?.disabledTools.orEmpty()
        conversations.setDisabledTools(conversationId, dev.locus.core.model.ChatMode.withMode(current, mode))
    }

    /**
     * Approve and run on a proposed plan. On this chat's model it starts at once. On another model (plan mode's
     * "Run with", docs/design/plan-run.md) it asks first when [PlanRun.needsConfirm] says so: always for a
     * provider this chat doesn't use, the first time, and when the first request's estimate is over the threshold.
     */
    fun approvePlan() {
        val state = uiState.value
        val provider = state.provider
        val runOn = planRunWith.value
        if (runOn == null || provider == null) {
            runner.approvePlan(conversationId)
            return
        }
        val chat = ModelRef(provider.id, provider.model)
        val lists = state.picker.lists
        val estimate = planRunEstimate(state.providers, state.picker.catalog, state.tokens.context, chat, runOn)
        val confirm = PlanRunConfirm(
            chat = CompareChoice(chat, compareTitle(chat, lists)),
            run = CompareChoice(runOn, compareTitle(runOn, lists)),
            estimate = estimate,
            first = !planRunConfirmed.value,
            otherProvider = state.providers.firstOrNull { it.id == runOn.providerId }?.name?.takeIf { runOn.providerId != chat.providerId },
        )
        if (PlanRun.needsConfirm(planRunConfirmed.value, chat, runOn, estimate)) {
            _planRunConfirm.value = confirm
            return
        }
        startPlanRun(runOn)
    }

    /** Plan mode's "Run with": the model the plan runs on once approved; null (or this chat's model) for the chat's own. */
    fun setPlanRun(ref: ModelRef?) {
        val state = uiState.value
        // A pick of a provider's default names no model: it's that provider's default.
        val resolved = ref?.let { r -> if (r.model.isBlank()) state.providers.firstOrNull { it.id == r.providerId }?.let { ModelRef(it.id, it.model) } else r }
        planRunWith.value = PlanRun.runOn(state.provider?.let { ModelRef(it.id, it.model) }, resolved)
    }

    private val _planRunConfirm = MutableStateFlow<PlanRunConfirm?>(null)

    /** An approval on another model waiting for the user's OK on its estimate and provider; null when none. */
    internal val planRunConfirm: StateFlow<PlanRunConfirm?> = _planRunConfirm

    private val planRunConfirmed = settings.settings.map { it.planRunConfirmed }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** The user said yes: the plan runs on the picked model, and later approvals on its provider ask only when they cost more. */
    fun confirmPlanRun() {
        val c = _planRunConfirm.value ?: return
        _planRunConfirm.value = null
        viewModelScope.launch { settings.setPlanRunConfirmed() }
        startPlanRun(c.run.ref)
    }

    /** Not now: nothing runs, the plan still waits, and the picked model stays picked. */
    fun dismissPlanRunConfirm() {
        _planRunConfirm.value = null
    }

    private fun startPlanRun(ref: ModelRef) {
        runner.approvePlan(conversationId, ref)
        // One approval uses the pick up: the next plan starts on this chat's model again.
        planRunWith.value = null
    }

    /** Cancel on a proposed plan: nothing runs, and plan mode goes off so the card stops asking. */
    fun cancelPlan() = viewModelScope.launch {
        planRunWith.value = null
        conversations.setPlanMode(conversationId, false)
    }

    fun answer(callId: String, approved: Boolean) = runner.answer(callId, approved)

    /** Allow, and remember it for this chat or always (docs/design/remembered-approvals.md). */
    fun answerRemembering(callId: String, answer: dev.locus.core.agent.ApprovalAnswer) = runner.answer(callId, answer)

    /** Deny, with the user's reason for the agent (the card's "Deny with a reason"). */
    fun denyWithReason(callId: String, reason: String) = runner.denyWithReason(callId, reason)

    fun answerQuestion(callId: String, answer: dev.locus.core.agent.tools.QuestionAnswer) {
        runner.answerQuestion(callId, answer)
    }

    fun runAnyway(callId: String) = runner.runAnyway(conversationId, callId)

    fun dismissReviewerBlock(callId: String) = runner.dismissReviewerBlock(conversationId, callId)

    fun dismissMessages() = runner.dismissMessages(conversationId)

    /** Runs the turn after [fromMessageId] again, as a new branch beside the old reply. */
    fun regenerate(fromMessageId: String) = runner.regenerate(conversationId, fromMessageId)

    /**
     * Sends [text] as an edit of the user message [messageId], on a new branch; composer attachments are added.
     * False when it wasn't started (the chat was busy, which it says): the attachments stay, and the screen
     * keeps the text and the edit (#339).
     */
    fun edit(messageId: String, text: String): Boolean {
        val started = runner.edit(conversationId, messageId, text, pending.value)
        if (started) pending.value = emptyList()
        return started
    }

    /** Shows the branch through [messageId] (a sibling from a ‹ i/n › switcher). */
    fun switchBranch(messageId: String) = runner.switchBranch(conversationId, messageId)

    // ---- Rewind here and Summarise from here (docs/design/rewind.md) -----------------------------

    private val _rewind = MutableStateFlow<dev.locus.core.data.agent.RewindPreview?>(null)

    /** What Rewind here would do, while its confirm sheet is open; null otherwise. */
    val rewindPreview: StateFlow<dev.locus.core.data.agent.RewindPreview?> = _rewind

    /** Opens Rewind here's confirm sheet for [messageId]: what the files and the chat would go back to. */
    fun prepareRewind(messageId: String) {
        viewModelScope.launch { _rewind.value = runner.previewRewind(conversationId, messageId) }
    }

    fun dismissRewind() {
        _rewind.value = null
    }

    /**
     * Rewinds to the message in the open sheet. A user message's text comes back through [onDraft] for the
     * composer (its attachments go back to the pending ones).
     */
    fun confirmRewind(onDraft: (String) -> Unit) {
        val preview = _rewind.value ?: return
        _rewind.value = null
        viewModelScope.launch {
            val result = runner.rewind(conversationId, preview.messageId) ?: return@launch
            result.draft?.let(onDraft)
        }
    }

    /** Summarise from here on [messageId], with the user's [instructions]; the draft then waits for review. */
    fun summariseFrom(messageId: String, instructions: String) = runner.summariseFrom(conversationId, messageId, instructions.ifBlank { null })

    /** Uses the reviewed draft summary, as edited to [text]. */
    fun useSummary(text: String) = runner.useSummary(conversationId, text)

    fun discardSummary() = runner.discardSummary(conversationId)

    /** Saves [text] as the summary of the checkpoint [checkpointId] the model hasn't read yet. */
    fun editSummary(checkpointId: String, text: String) {
        viewModelScope.launch { runner.editSummary(conversationId, checkpointId, text) }
    }

    /**
     * Starts a new chat from this one: up to and including the reply [messageId], or for a user message
     * everything before it, with its text handed back as a draft. Calls [onCreated] with the new chat.
     */
    fun fork(messageId: String, userMessage: Boolean, onCreated: (id: String, draft: String?) -> Unit) = viewModelScope.launch {
        val draft = if (userMessage) conversations.history(conversationId).firstOrNull { it.id == messageId }?.userText else null
        conversations.fork(conversationId, messageId, inclusive = !userMessage)?.let { onCreated(it.id, draft) }
    }

    /** Copies a chat export into the workspace's `exports` folder (never overwriting); returns its workspace path. */
    suspend fun saveExport(name: String, source: java.io.File): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "")
        var target = files.resolve("exports/$name")
        var n = 2
        while (dev.locus.core.model.FileTrees.exists(target)) target = files.resolve("exports/$stem (${n++}).$extension")
        // Never through a link a Linux program left at the name or on the way.
        files.write(target) { out -> source.inputStream().use { it.copyTo(out) } }
        files.relative(target)
    }

    /** Writes an artifact's source into the workspace's `artifacts` folder (never overwriting); returns its workspace path. */
    suspend fun saveArtifact(name: String, content: String): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val stem = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "html")
        var target = files.resolve("artifacts/$stem.$extension")
        var n = 2
        while (target.exists()) target = files.resolve("artifacts/$stem ($n).$extension").also { n++ }
        // Never through a link a Linux program left at the name or on the way.
        files.writeText(target, content)
        files.relative(target)
    }

    private fun toItems(
        messages: List<Message>,
        branches: Map<String, Branch>,
        changed: Map<String, List<dev.locus.core.data.repository.TrackedChange>>,
        receiptList: List<dev.locus.core.model.TaskReceipt>,
        scope: dev.locus.core.model.ChatScopeSpec?,
        shellNotes: Map<String, List<dev.locus.core.data.repository.ShellNote>> = emptyMap(),
    ): List<ChatItem> =
        transcriptItems(messages, branches, changed, receiptList, shellNotes).map { if (it is ChatItem.SentFile) it.copy(file = sentFileInfo(files, scope, it.path)) else it }
}

/**
 * Stats a file send_file sent (on the transcript's background thread); null when it's gone or unsafe.
 * [path] resolves as send_file resolved it: in a project chat ([scope]) inside the project's folder,
 * otherwise in the whole workspace, never outside either. [SentFileInfo.relativePath] is relative to the
 * whole workspace, as the Workspace screen and the documents provider name files.
 */
internal fun sentFileInfo(
    files: dev.locus.core.agent.tools.Workspace,
    scope: dev.locus.core.model.ChatScopeSpec?,
    path: String,
    mimeOf: (extension: String) -> String? = { android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) },
): SentFileInfo? = runCatching {
    val f = dev.locus.core.agent.ChatScope.with(scope) { files.resolve(path) }
    if (!f.isFile) return@runCatching null
    val mime = runCatching { mimeOf(f.extension.lowercase()) }.getOrNull() ?: "application/octet-stream"
    SentFileInfo(f.name, f.length(), f.absolutePath, mime, files.stored(f))
}.getOrNull()

private data class Transcript(
    val items: List<ChatItem>,
    /** [items] grouped as the list shows them ([groupSteps]). */
    val rows: List<TranscriptRow>,
    val tokens: ChatTokens,
    val todos: List<TodoItem>?,
    /** What the saved messages need from a model, before the composer's additions. */
    val needs: dev.locus.core.llm.ModelRequirements = dev.locus.core.llm.ModelRequirements(tools = true),
    /** Whether the chat has read outside content anywhere ([dev.locus.core.agent.Taint.sourcesIn]). */
    val outsideContent: Boolean = false,
    /** Hosts the user typed in the chat. */
    val typedHosts: Set<String> = emptySet(),
    val actions: Map<String, MessageActions> = emptyMap(),
    val continuation: String? = null,
    val editableCheckpoint: String? = null,
)

/** What the chat screen shows of its browser ([forChat]). */
internal data class ChatBrowser(val hasPage: Boolean, val title: String, val url: String, val handoffReason: String?)

/**
 * [ChatBrowser]s, emitted only when one of their fields changes: the browser's state also changes with
 * each loading-progress percent, its tabs and its dialogs, none of which the chat's state reads.
 */
internal fun Flow<dev.locus.core.browser.BrowserState>.forChat(): Flow<ChatBrowser> =
    map { ChatBrowser(it.hasPage, it.title, it.url, it.handoffReason) }.distinctUntilChanged()

/**
 * Whether the chat runs on the device, with the recent on-device reply speeds when it does. A cloud
 * chat gets no speeds, so an on-device reply in another chat doesn't rebuild its transcript.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun onDeviceSpeeds(onDeviceChat: Flow<Boolean>, recent: Flow<Map<String, dev.locus.core.ondevice.TurnSpeed>>): Flow<Pair<Boolean, Map<String, dev.locus.core.ondevice.TurnSpeed>>> =
    onDeviceChat.distinctUntilChanged().flatMapLatest { on -> if (on) recent.map { true to it } else flowOf(false to emptyMap()) }

private data class Extras(
    val browser: ChatBrowser,
    val pending: List<Part.Attachment>,
    val models: Map<String, ModelList>,
    /** The second model for the next send (Compare models); null for none. */
    val compare: ModelRef?,
    val catalog: ModelCatalogIndex?,
    val connectors: List<ChatConnector>,
    /** The active connectors' addresses: hosts the user set up, so links to them open in one tap. */
    val connectorAddresses: List<String> = emptyList(),
    /** The model the waiting plan runs on (plan mode's "Run with"); null for the chat's own. */
    val planRun: ModelRef? = null,
    val picked: dev.locus.core.browser.PickedElement? = null,
)

/** Replies in [ids] marked as written after the chat read outside content. */
internal fun List<ChatItem>.markOutsideContent(ids: Set<String>): List<ChatItem> =
    if (ids.isEmpty()) this else map { if (it is ChatItem.Assistant && it.key in ids) it.copy(outsideContent = true) else it }

/**
 * One user message to the next is one turn. Text the model wrote before a later tool call in the
 * same turn is narration ([ChatItem.Note]); only text after the turn's last tool call is the reply.
 * [branches] (from the chat's thread) puts switchers on user messages and turns that have alternatives.
 */
internal fun transcriptItems(
    messages: List<Message>,
    branches: Map<String, Branch> = emptyMap(),
    changes: Map<String, List<dev.locus.core.data.repository.TrackedChange>> = emptyMap(),
    /** Finished tasks' receipts; each goes under the turn holding its [dev.locus.core.model.TaskReceipt.afterMessageId]. */
    receipts: List<dev.locus.core.model.TaskReceipt> = emptyList(),
    /** By turn id: commands whose changes weren't tracked (docs/design/shell-snapshots.md), shown on the turn's changes card. */
    shellNotes: Map<String, List<dev.locus.core.data.repository.ShellNote>> = emptyMap(),
): List<ChatItem> {
    val results = messages.filter { it.role == Role.TOOL }.flatMap { it.toolResults }.associateBy { it.callId }
    val receiptsAfter = receipts.groupBy { it.afterMessageId }
    // Receipts whose task ended in the turn being collected; they go after everything that turn shows.
    val endedHere = mutableListOf<dev.locus.core.model.TaskReceipt>()
    val out = mutableListOf<ChatItem>()
    val turn = mutableListOf<Message>()
    // The message the current turn answers; a turn's first step is where regenerating branches.
    var from: String? = null
    var turnStart: String? = null
    val lastTurnStart = messages.lastOrNull { it.startsTurn() }?.let { last -> messages.drop(messages.indexOf(last) + 1).firstOrNull()?.id }
    val superseded = messages.mapNotNullTo(HashSet()) { m -> m.parts.filterIsInstance<Part.Checkpoint>().lastOrNull()?.supersedes }
    fun flushTurn() {
        val start = turnStart
        val answered = from
        val info = if (start != null && answered != null) TurnBranch(answered, branches[start], last = start == lastTurnStart) else null
        // The files this turn changed, after everything else it showed.
        val changed = start?.let { s ->
            val files = changes[s].orEmpty()
            val notes = shellNotes[s].orEmpty()
            ChatItem.Changes("$s:changes", s, files, notes).takeIf { files.isNotEmpty() || notes.isNotEmpty() }
        }
        var items = turnItems(turn, results) + listOfNotNull(changed)
        val reply = items.indexOfLast { it is ChatItem.Assistant }
        // A task that ended normally with this reply puts its receipt on the reply's meta line; anything
        // else (failed, stopped, paused, no reply) keeps a status line of its own.
        val onReply = endedHere.lastOrNull { it.outcome == dev.locus.core.model.TaskOutcome.DONE }?.takeIf { reply >= 0 }
        if (onReply != null) items = items.mapIndexed { i, item -> if (i == reply) (item as ChatItem.Assistant).copy(receipt = onReply) else item }
        out += when {
            info == null -> items
            reply >= 0 && items.drop(reply + 1).all { it is ChatItem.SentFile || it is ChatItem.ProviderDraft || it is ChatItem.Changes } ->
                items.mapIndexed { i, item -> if (i == reply) (item as ChatItem.Assistant).copy(turn = info, model = if (info.branch != null) replyModel(turn, item.key) else null) else item }
            info.branch != null || info.last -> items + ChatItem.TurnEnd("${start}:end", info)
            else -> items
        }
        out += endedHere.map { ChatItem.Receipt("receipt:${it.taskId}", it, attached = it === onReply) }
        endedHere.clear()
        turn.clear()
        turnStart = null
    }
    messages.forEach { message ->
        val ends = receiptsAfter[message.id].orEmpty()
        // A note from Locus belongs to the turn it joined: an undo the agent was told about mid-task shows
        // nothing; a call the user ran anyway mid-task shows as a step of that turn.
        if (ModeNote.isAgentNote(message)) {
            if (ModeNote.ranAnyway(message) != null || ModeNote.proposalApproved(message) != null || dev.locus.core.model.RuleNote.runs(message).isNotEmpty()) turn += message
            endedHere += ends
            return@forEach
        }
        when (message.role) {
            Role.USER -> {
                flushTurn()
                from = message.id
                // A summary the user corrected shows once, as the corrected one; the earlier text stays stored.
                if (message.id in superseded) return@forEach
                out += message.parts.filterIsInstance<Part.Checkpoint>().lastOrNull()
                    ?.let {
                        ChatItem.Checkpoint(message.id, it.summary, it.replacedMessages, partial = it.from != null, edited = it.supersedes != null, keptAfter = it.coversUpTo != null)
                    }
                    ?: ChatItem.User(
                        message.id, message.userText, message.attachments,
                        planMode = ModeNote.isPlanMode(message),
                        branch = branches[message.id],
                        midTask = ModeNote.isMidTask(message),
                        picked = message.parts.firstNotNullOfOrNull { p -> (p as? Part.Text)?.takeIf { ModeNote.isResult(it.text) }?.let { dev.locus.core.browser.PickedElement.shownIn(it.text) } },
                    )
            }
            Role.TOOL -> if (turnStart == null) turnStart = message.id
            Role.ASSISTANT -> {
                if (turnStart == null) turnStart = message.id
                turn += message
            }
        }
        endedHere += ends
    }
    flushTurn()
    return resolvePlans(out).withPlanRuns(messages)
}

/**
 * A plan's fate is decided by what follows it: the approval message, some other reply, or nothing yet.
 * Plans still waiting are marked [PlanStatus.Waiting] here; [markWaitingPlan] keeps that only while no
 * run is going.
 */
internal fun resolvePlans(items: List<ChatItem>): List<ChatItem> = items.mapIndexed { i, item ->
    if (item !is ChatItem.Plan) return@mapIndexed item
    val reply = items.drop(i + 1).firstOrNull { it is ChatItem.User } as ChatItem.User?
    item.copy(
        status = when {
            reply == null -> PlanStatus.Waiting
            reply.text.trim() == AgentControlTools.PLAN_APPROVED -> PlanStatus.Approved
            else -> PlanStatus.Answered
        },
    )
}

/**
 * The checklist of the latest turn: written after the last user message. Older turns' lists are history.
 * A message told mid-task belongs to the task it joined, so it doesn't start a new list.
 */
internal fun currentTodos(messages: List<Message>): List<TodoItem>? {
    val lastUser = messages.indexOfLast { it.startsTurn() && it.parts.none { p -> p is Part.Checkpoint } && !ModeNote.isMidTask(it) }
    return Todos.latest(messages.drop(lastUser + 1))?.takeIf { it.isNotEmpty() }
}

/** The note under a reply a backup model wrote: which model answered, and which couldn't. */
internal fun fallbackNote(message: Message): UiText? {
    val reply = message.reply ?: return null
    val from = reply.fallbackFrom ?: return null
    val answered = reply.model?.let(dev.locus.core.model.ModelNames::short)?.let(UiText::Plain) ?: UiText.Res(R.string.chat_fallback_backup_model)
    return UiText.Res(R.string.chat_fallback_note, answered, from)
}

internal fun turnItems(turn: List<Message>, results: Map<String, Part.ToolResult>): List<ChatItem> {
    if (turn.isEmpty()) return emptyList()
    // Files handed to the user go at the end of the turn, under the reply.
    val sent = mutableListOf<ChatItem>()
    val entries = buildList<ChatItem> {
        turn.forEach { message ->
            if (message.role == Role.USER) {
                ModeNote.ranAnyway(message)?.let { add(ChatItem.Note("${message.id}:ran", it, ranAnyway = true)) }
                ModeNote.proposalApproved(message)?.let { add(ChatItem.Note("${message.id}:proposal", it, approvedProposal = true)) }
                // A project rule's run (docs/design/rules.md): one step per rule, with what it printed.
                dev.locus.core.model.RuleNote.runs(message).forEachIndexed { i, (info, output) ->
                    add(ChatItem.Note("${message.id}:rule$i", ruleEnglish(info), rule = info, ruleOutput = output?.let(dev.locus.core.model.RuleNote::displayOutput)))
                }
                return@forEach
            }
            message.reasoning?.let { r -> add(ChatItem.Thought("${message.id}:thought", r.content, r.durationMs, inSteps = message.toolCalls.isNotEmpty())) }
            if (message.text.isNotBlank()) add(ChatItem.Assistant(message.id, message.text, fallbackNote = fallbackNote(message)))
            message.toolCalls.forEach { made ->
                // A tool run through call_tool shows as that tool (docs/design/tool-discovery.md).
                val call = dev.locus.core.model.DiscoveryTools.unwrap(made.name, made.argumentsJson)
                    .let { (name, args) -> if (name == made.name) made else made.copy(name = name, argumentsJson = args) }
                val key = "${message.id}:${call.id}"
                when (call.name) {
                    // The checklist shows in its own card above the composer, not as a step.
                    AgentControlTools.TODO_WRITE -> Unit
                    AgentControlTools.PLAN_PROPOSE -> {
                        val plan = Plans.parse(call.argumentsJson)
                        if (plan != null && results[call.id]?.isError != true) add(ChatItem.Plan(key, plan, PlanStatus.Waiting, plannedBy = replyModel(listOf(message), message.id)))
                        else add(ChatItem.ToolCall(key, call.name, call.argumentsJson, results[call.id]))
                    }
                    dev.locus.core.model.ProviderDrafts.TOOL -> {
                        val result = results[call.id]
                        val drafted = dev.locus.core.model.ProviderDrafts.call(call.argumentsJson)
                        // The step stays in the steps card; the card joins the end of the turn, like a sent file.
                        add(ChatItem.ToolCall(key, call.name, call.argumentsJson, result))
                        if (drafted != null && result != null && !result.isError) sent += ChatItem.ProviderDraft("$key:draft", drafted.name, drafted.host)
                    }
                    dev.locus.core.agent.tools.SendFile.NAME -> {
                        val result = results[call.id]
                        val parsed = dev.locus.core.agent.tools.SendFile.parse(call.argumentsJson)
                        if (parsed != null && result != null && !result.isError) sent += ChatItem.SentFile(key, parsed.first, parsed.second)
                        else add(ChatItem.ToolCall(key, call.name, call.argumentsJson, result))
                    }
                    dev.locus.core.agent.tools.GenerateImage.NAME -> {
                        val result = results[call.id]
                        val path = dev.locus.core.agent.tools.GenerateImage.parsePath(call.argumentsJson)
                        // The step stays in the steps card; the picture joins the end of the turn as a file card.
                        add(ChatItem.ToolCall(key, call.name, call.argumentsJson, result))
                        if (path != null && result != null && !result.isError) sent += ChatItem.SentFile("$key:image", path, null)
                    }
                    else -> {
                        val item = ChatItem.ToolCall(key, call.name, call.argumentsJson, results[call.id])
                        add(verificationOf(item) ?: item)
                    }
                }
            }
        }
    }
    val lastTool = entries.indexOfLast { it is ChatItem.ToolCall || it is ChatItem.Verification }
    val lastText = entries.indexOfLast { it is ChatItem.Assistant }
    val usages = turn.mapNotNull { it.usage }
    val usage = usages.lastOrNull()?.let { last ->
        TurnUsage(
            lastInput = last.input,
            output = usages.sumOf { it.output.toLong() },
            input = usages.sumOf { it.input.toLong() },
            cacheRead = usages.sumOf { it.cacheRead.toLong() },
        )
    }
    return entries.mapIndexed { i, item ->
        when {
            item !is ChatItem.Assistant -> item
            i < lastTool -> ChatItem.Note(item.key, item.text)
            i == lastText -> item.copy(usage = usage)
            else -> item
        }
    } + sent
}

/**
 * A finished run_command that built or tested something, as a verification card; null for anything else
 * (other commands, calls that didn't run, ones still running).
 */
internal fun verificationOf(call: ChatItem.ToolCall): ChatItem.Verification? {
    if (call.name != "run_command") return null
    val result = call.result ?: return null
    val outcome = dev.locus.core.model.Verification.ofRunCommand(call.argumentsJson, result.content, result.isError) ?: return null
    return ChatItem.Verification(call.key, call, outcome)
}

/** Puts the backend and speed under on-device replies this process produced (matched by their text). */
internal fun List<ChatItem>.withSpeeds(speeds: Map<String, dev.locus.core.ondevice.TurnSpeed>): List<ChatItem> =
    if (speeds.isEmpty()) this
    else map { item ->
        if (item !is ChatItem.Assistant) return@map item
        val speed = speeds[item.text.trim()]?.takeIf { it.decodePerSecond != null }
        if (speed == null) item else item.copy(speed = speed)
    }

internal fun chatProvider(p: dev.locus.core.model.ProviderConfig) =
    ChatProvider(
        p.id, p.name, p.baseUrl, p.model, p.format == dev.locus.core.model.ApiFormat.ON_DEVICE, p.contextWindow,
        supportsEffort = Effort.supports(p.format, p.baseUrl),
        defaultEffort = Effort.ofProvider(p.effort, p.format, p.baseUrl, p.model),
        defaultEffortNote = Effort.describeProviderDefault(p.effort, p.format, p.baseUrl, p.model),
        format = p.format,
    )

private fun tokens(messages: List<Message>, window: Int?): ChatTokens {
    val usages = messages.mapNotNull { it.usage }
    // After a compaction checkpoint the old size no longer applies; the next request reports the new one.
    val sinceCheckpoint = messages.drop(messages.indexOfLast { m -> m.parts.any { it is Part.Checkpoint } } + 1)
    return ChatTokens(
        context = sinceCheckpoint.mapNotNull { it.usage }.lastOrNull()?.context ?: 0,
        window = window,
        requests = usages.size,
        totalInput = usages.sumOf { it.input.toLong() },
        totalOutput = usages.sumOf { it.output.toLong() },
        totalCached = usages.sumOf { it.cacheRead.toLong() },
        totalCacheWritten = usages.sumOf { it.cacheWrite.toLong() },
        recentSteps = usages.withIndex().toList().takeLast(RECENT_STEPS).map { (i, u) -> StepCache(i + 1, u.input, u.cacheRead, u.cacheWrite, u.cacheWrite1h) },
    )
}

/** How many of the latest requests the context sheet lists with their cache use. */
private const val RECENT_STEPS = 8

/** One request's prompt and how much of it the provider read from or wrote to its cache. */
data class StepCache(val number: Int, val input: Int, val read: Int, val written: Int, val written1h: Int)

/** The chat screen's small inputs that change together rarely: attachments, Compare's and Run with's picks, the picked element. */
private data class ExtrasInputs(
    val pending: List<Part.Attachment>,
    val compareWith: ModelRef?,
    val planRun: ModelRef?,
    val picked: dev.locus.core.browser.PickedElement?,
)
