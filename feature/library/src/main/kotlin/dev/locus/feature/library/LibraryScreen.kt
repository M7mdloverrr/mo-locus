package dev.locus.feature.library

import dev.locus.core.model.SettingsDestination
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.designsystem.SecretContent
import dev.locus.core.designsystem.asString
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.agent.home.AgentHome
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.rememberLocalNetworkGate
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Segmented
import dev.locus.core.designsystem.Tone
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.relativeTime
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ExpandableRow
import dev.locus.core.designsystem.ConnectorIcon
import dev.locus.core.designsystem.LoadingState
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.repository.ProjectMemory
import androidx.compose.foundation.layout.Box
import dev.locus.core.ui.displayName

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryRoute(
    onBack: () -> Unit,
    initialTab: Int = 0,
    /** A template id from the catalogue to open right away (Settings → Integrations → Use the official MCP server). */
    initialTemplate: String? = null,
    /** Opens a chat (a workflow run from Library starts one). */
    onOpenChat: (String) -> Unit = {},
    /** Opens Memory's "Suggest memories from imported chats" right away (from an import's outcome). */
    suggestMemories: Boolean = false,
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(if (initialTemplate != null) 2 else initialTab) }
    // Where Add an MCP server is: null (closed), the picker, the custom form, or a template's id.
    var addingMcp by rememberSaveable {
        mutableStateOf(
            when {
                initialTemplate == dev.locus.core.data.connectors.ConnectorTemplates.PICKER -> McpStep.SERVICES
                initialTemplate != null && McpTemplates.byId(initialTemplate) != null -> McpStep.template(initialTemplate)
                else -> null
            },
        )
    }

    val library = (state as? LibraryUiState.Ready)?.library
    val pendingSkills = library?.skills?.count { it.draft } ?: 0
    val toolChanges by viewModel.pendingTools.collectAsStateWithLifecycle()
    val pendingConnectors = library?.connectors?.count { it.draft || toolChanges[it.connector.id].orEmpty().isNotEmpty() } ?: 0
    val pendingAgents = library?.agents?.count { it.draft } ?: 0
    LocusScreen(stringResource(R.string.library_title), onBack = onBack) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
        // Plain tab names fit at 360dp; what waits for review is said once, under the tabs.
        Segmented(
            listOf(
                stringResource(R.string.library_tab_memory),
                stringResource(R.string.library_tab_skills),
                stringResource(R.string.library_tab_connectors),
                stringResource(R.string.library_tab_helpers),
            ),
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            selectedTint = { i ->
                if ((i == 1 && pendingSkills > 0) || (i == 2 && pendingConnectors > 0) || (i == 3 && pendingAgents > 0)) Locus.colors.onCautionContainer else null
            },
        )
        pendingReviewLine(pendingSkills, pendingConnectors, pendingAgents)?.let {
            Text(it, Modifier.padding(start = Spacing.lg + Spacing.lg, end = Spacing.lg, bottom = Spacing.xs), style = LocusType.supporting, color = Locus.colors.onCautionContainer)
        }
        val modifier = Modifier
        when (val s = state) {
            LibraryUiState.Loading -> LoadingState(modifier)
            is LibraryUiState.Failed -> EmptyState(
                stringResource(R.string.library_load_failed_title),
                s.message.asString(),
                modifier,
                icon = LocusIcons.Library,
                action = { Button(onClick = viewModel::retryLoad) { Text(stringResource(R.string.library_action_try_again)) } },
            )
            is LibraryUiState.Ready -> Column(modifier.fillMaxSize()) {
                val error by viewModel.error.collectAsStateWithLifecycle()
                error?.let { ActionErrorBanner(it, onDismiss = viewModel::dismissError) }
                Box(Modifier.weight(1f)) {
                    val library = s.library
                    when (tab) {
                        0 -> MemoryTab(library, viewModel, Modifier, onOpenChat = onOpenChat, suggestNow = suggestMemories)
                        1 -> SkillsTab(library, viewModel, Modifier, onOpenChat = onOpenChat)
                        2 -> ConnectorsTab(library, viewModel, Modifier, addingMcp, onAddingMcp = { addingMcp = it })
                        else -> AgentsTab(library, viewModel, Modifier)
                    }
                }
            }
        }
    }    }
}

/** "To review: 1 skill, 2 connectors", or null when nothing waits. */
@Composable
internal fun pendingReviewLine(skills: Int, connectors: Int, helpers: Int): String? {
    val parts = listOfNotNull(
        skills.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.library_review_skills, it, it) },
        connectors.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.library_review_connectors, it, it) },
        helpers.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.library_review_helpers, it, it) },
    )
    return if (parts.isEmpty()) null else stringResource(R.string.library_review_line, parts.joinToString(", "))
}

/** A Library action that failed: what and why, with Try again when it can be retried. */
@Composable
private fun ActionErrorBanner(error: LibraryError, onDismiss: () -> Unit) {
    val message = error.message.asString()
    Banner(
        message,
        Tone.Critical,
        Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        title = error.title.asString(),
        actionsBelow = dev.locus.core.designsystem.hasSettingsAction(message, error.settings ?: SettingsDestination.inText(message)),
    ) {
        // "… a GitHub token in Settings → Integrations → GitHub": a button that opens it, whatever language the message is in.
        dev.locus.core.designsystem.SettingsActionFor(message, error.settings ?: SettingsDestination.inText(message))
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.library_action_dismiss)) }
        error.retry?.let { retry -> TextButton(onClick = retry) { Text(stringResource(R.string.library_action_try_again)) } }
    }
}

internal val listPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm, bottom = Spacing.xxl)

/** A memory topic and where it's saved: general memory ([project] null) or a project's own. */
private data class MemoryTarget(val topic: AgentHome.MemoryTopic, val project: ProjectMemory? = null) {
    /** What a saved sheet remembers it by: the project's id (empty for general memory) and the topic's name. */
    val key: String get() = "${project?.projectId.orEmpty()}/${topic.name}"
}

/** The topic [key] ([MemoryTarget.key]) names in [library], or null once it's gone. */
private fun memoryTarget(library: Library, key: String?): MemoryTarget? {
    if (key == null) return null
    val projectId = key.substringBefore('/')
    val name = key.substringAfter('/')
    if (projectId.isEmpty()) return library.memory.firstOrNull { it.name == name }?.let { MemoryTarget(it) }
    val project = library.projectMemory.firstOrNull { it.projectId == projectId } ?: return null
    return project.topics.firstOrNull { it.name == name }?.let { MemoryTarget(it, project) }
}

@Composable
private fun MemoryTab(library: Library, viewModel: LibraryViewModel, modifier: Modifier, onOpenChat: (String) -> Unit, suggestNow: Boolean = false) {
    // Saved by key, so an open sheet (and an edit in progress) comes back after a rotation.
    var editingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var forgettingKey by rememberSaveable { mutableStateOf<String?>(null) }
    var movingKey by rememberSaveable { mutableStateOf<String?>(null) }
    val editing = memoryTarget(library, editingKey)
    val forgetting = memoryTarget(library, forgettingKey)
    val moving = memoryTarget(library, movingKey)
    if (library.memory.isEmpty() && library.projectMemory.isEmpty()) {
        Column(modifier.fillMaxSize()) {
            // Shown only with imported chats: a new memory may start from them (docs/design/import-chats.md).
            MemorySuggestEntry(openNow = suggestNow, modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm))
            EmptyState(
                stringResource(R.string.library_memory_empty_title),
                stringResource(R.string.library_memory_empty_body),
                Modifier.weight(1f),
                icon = LocusIcons.Note,
            )
        }
    } else {
        LazyColumn(modifier.fillMaxSize(), contentPadding = listPadding) {
            item { SectionNote(stringResource(R.string.library_memory_intro)) }
            // Never on its own: one helper-model request when tapped, then a review (docs/design/memory-approval.md).
            item(key = "tidy") { MemoryTidyEntry() }
            // Only with imported chats; on tap, a few helper-model requests and the same review (docs/design/import-chats.md).
            item(key = "suggest") { MemorySuggestEntry(openNow = suggestNow) }
            if (library.projectMemory.isNotEmpty()) item { SectionLabel(stringResource(R.string.library_memory_general_label)) }
            item {
                if (library.memory.isEmpty()) {
                    SectionNote(stringResource(R.string.library_memory_general_empty))
                } else {
                    MemoryCard(library.memory.map { MemoryTarget(it) }, library, onOpenChat, onEdit = { editingKey = it.key }, onForget = { forgettingKey = it.key }, onMove = null)
                }
            }
            library.projectMemory.forEach { project ->
                item(key = "project-${project.projectId}") {
                    Column {
                        SectionLabel(project.projectName)
                        SectionNote(stringResource(R.string.library_memory_project_note))
                        MemoryCard(project.topics.map { MemoryTarget(it, project) }, library, onOpenChat, onEdit = { editingKey = it.key }, onForget = { forgettingKey = it.key }, onMove = { movingKey = it.key })
                    }
                }
            }
        }
    }
    editing?.let { target ->
        val topic = target.topic
        var summary by rememberSaveable(target.key) { mutableStateOf(topic.summary) }
        var content by rememberSaveable(target.key) { mutableStateOf(topic.content) }
        LocusSheet(
            title = topic.name.replace('-', ' '),
            subtitle = target.project?.let { stringResource(R.string.library_memory_edit_subtitle_project, it.projectName) }
                ?: stringResource(R.string.library_memory_edit_subtitle),
            onDismiss = { editingKey = null },
            action = stringResource(R.string.library_action_save),
            actionEnabled = content.isNotBlank(),
            onAction = { viewModel.saveMemory(topic.name, summary, content, target.project?.projectId); editingKey = null },
        ) {
            OutlinedTextField(summary, { summary = it }, label = { Text(stringResource(R.string.library_memory_summary_label)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(content, { content = it }, label = { Text(stringResource(R.string.library_memory_note_label)) }, minLines = 5, modifier = Modifier.fillMaxWidth())
        }
    }
    forgetting?.let { target ->
        ConfirmRemove(
            title = stringResource(R.string.library_memory_forget_title, target.topic.name.replace('-', ' ')),
            body = target.project?.let { stringResource(R.string.library_memory_forget_body_project, it.projectName) }
                ?: stringResource(R.string.library_memory_forget_body),
            action = stringResource(R.string.library_memory_forget),
            onDismiss = { forgettingKey = null },
            onConfirm = { viewModel.forgetMemory(target.topic.name, target.project?.projectId); forgettingKey = null },
        )
    }
    moving?.let { target ->
        val project = target.project ?: return@let
        val replaces = library.memory.any { it.name == target.topic.name }
        LocusSheet(
            title = stringResource(R.string.library_memory_move_title, target.topic.name.replace('-', ' ')),
            subtitle = stringResource(if (replaces) R.string.library_memory_move_body_replaces else R.string.library_memory_move_body, project.projectName),
            onDismiss = { movingKey = null },
            action = stringResource(R.string.library_memory_move),
            actionTone = if (replaces) Tone.Caution else Tone.Brand,
            onAction = { viewModel.moveMemoryToGeneral(project.projectId, target.topic.name); movingKey = null },
        ) {}
    }
}

/** One memory's topics in a card: each opens to its note, where it came from, and its actions. */
@Composable
private fun MemoryCard(
    topics: List<MemoryTarget>,
    library: Library,
    onOpenChat: (String) -> Unit,
    onEdit: (MemoryTarget) -> Unit,
    onForget: (MemoryTarget) -> Unit,
    /** Null for general memory, which has nowhere to move to. */
    onMove: ((MemoryTarget) -> Unit)?,
) {
    val resources = LocalResources.current
    CardGroup {
        topics.forEachIndexed { i, target ->
            if (i > 0) GroupDivider(inset = Insets.iconRow)
            val topic = target.topic
            val origin = topic.provenance?.let { memoryOriginView(resources, it, it.chatId?.let(library.memoryChats::get)) }
            ExpandableRow(
                title = topic.name.replace('-', ' '),
                subtitle = topic.summary.ifBlank { stringResource(R.string.library_memory_no_summary) },
                icon = LocusIcons.Note,
                iconDescription = stringResource(if (target.project != null) R.string.library_memory_icon_project_note else R.string.library_memory_icon_note),
                // Only the time fits beside the title; who saved it is in the open row.
                meta = relativeTime(topic.modified),
                badge = origin?.warning?.let { stringResource(R.string.library_memory_needs_look) },
                expandKey = null,
            ) {
                origin?.let { MemoryOrigin(it, onOpenChat) }
                SelectionContainer { Text(topic.content, style = LocusType.rowSupporting) }
                // Actions wrap to a second line at a large font instead of running off the card.
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    onMove?.let { move -> TextButton(onClick = { move(target) }) { Text(stringResource(R.string.library_memory_move_to_general)) } }
                    TextButton(onClick = { onEdit(target) }) { Text(stringResource(R.string.library_action_edit)) }
                    TextButton(onClick = { onForget(target) }) { Text(stringResource(R.string.library_memory_forget), color = Locus.colors.critical) }
                }
            }
        }
    }
}

/**
 * Who saved a memory topic, when, and in which chat (tap to open it); a note saved while reading
 * outside content is flagged for checking.
 */
@Composable
private fun MemoryOrigin(origin: MemoryOriginView, onOpenChat: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xxs)) {
        SupportingText(stringResource(R.string.library_memory_origin, origin.who, origin.date))
        origin.chat?.let { chat ->
            Text(
                stringResource(R.string.library_memory_from_chat, chat.title),
                Modifier.clickable(onClickLabel = stringResource(R.string.library_memory_open_chat)) { onOpenChat(chat.id) }.padding(vertical = Spacing.xs),
                style = LocusType.supporting,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
        if (origin.chatGone) {
            SupportingText(stringResource(R.string.library_memory_chat_deleted))
        }
        origin.mergedFrom?.let { SupportingText(stringResource(R.string.library_memory_merged_from, it)) }
        origin.warning?.let { Text(it, style = LocusType.supporting, color = Locus.colors.onCautionContainer) }
    }
}

@Composable
private fun ConnectorsTab(
    library: Library,
    viewModel: LibraryViewModel,
    modifier: Modifier,
    addingMcp: String?,
    onAddingMcp: (String?) -> Unit,
) {
    val ui = ConnectorsTabState(
        // The connector and the vault secret name being set.
        secretForState = remember { mutableStateOf<Pair<ConnectorEntry, String>?>(null) },
        removingState = remember { mutableStateOf<ConnectorEntry?>(null) },
        // The connector whose tool changes are being reviewed.
        reviewingToolsState = rememberSaveable { mutableStateOf<String?>(null) },
        // The Home Assistant server whose always-confirm rules are being edited.
        editingRulesState = rememberSaveable { mutableStateOf<String?>(null) },
    )
    val setup by viewModel.serviceSetup.collectAsStateWithLifecycle()
    val signIn by viewModel.signInStatus.collectAsStateWithLifecycle()
    val toolChanges by viewModel.pendingTools.collectAsStateWithLifecycle()
    val actions = viewModel.connectorActions()
    // Look for tool changes on the remote servers already in use (their sign-in or key in place). Local
    // servers aren't started just for this; theirs show once a chat lists them.
    androidx.compose.runtime.LaunchedEffect(library.connectors) {
        viewModel.checkMcpTools(remoteMcpInUse(library.connectors))
    }
    LazyColumn(modifier.fillMaxSize(), contentPadding = listPadding) {
        signIn?.let { status ->
            item { SignInBanner(status, actions) }
        }
        item {
            SectionNote(stringResource(R.string.library_connectors_intro))
        }
        item { ConnectorGroup(library.connectors, toolChanges, ui, onAddingMcp, actions) }
    }
    // Outside the sheet: the sheet closes on Add while the permission question may still be open.
    val localNetwork = rememberLocalNetworkGate()
    AddPickerSheets(addingMcp, onAddingMcp, actions)
    ServiceSetupSheets(addingMcp, ServiceSetupHost(setup, localNetwork), onAddingMcp, actions)
    HomeRulesHost(library, ui, actions)
    McpTemplateHost(addingMcp, library, localNetwork, onAddingMcp, actions)
    if (addingMcp == McpStep.CUSTOM) {
        val form = CustomMcpForm(
            localState = rememberSaveable { mutableIntStateOf(0) },
            // Saved across rotation, like the Remote/Local choice.
            nameState = rememberSaveable { mutableStateOf("") },
            urlState = rememberSaveable { mutableStateOf("https://") },
            tokenState = rememberSaveable { mutableStateOf("") },
            local = rememberSaveable(saver = LocalMcpForm.Saver) { LocalMcpForm() },
        )
        CustomMcpSheet(form, library.linuxInstalled, localNetwork, onAddingMcp, actions)
    }
    ui.secretFor?.let { (entry, secretName) ->
        var value by rememberSaveable { mutableStateOf("") }
        KeySheet(entry to secretName, value, { value = it }, ui, actions)
    }
    ToolReviewHost(library, toolChanges, ui, actions)
    ui.removing?.let { entry -> RemoveConnectorSheet(entry, ui, actions) }
}

/**
 * A connector's leading tile: the logo of the template it was added from (the same lookup and
 * tiles as the Add an MCP server picker), else its first letter.
 */
@Composable
internal fun ConnectorTile(connector: Connector) {
    ConnectorIcon(
        id = McpTemplates.iconId(connector),
        name = connector.name,
        contentDescription = when {
            connector.local != null -> stringResource(R.string.library_connectors_icon_local_mcp)
            connector.kind == "mcp" -> stringResource(R.string.library_connectors_icon_mcp)
            else -> stringResource(R.string.library_connectors_icon_connector)
        },
    )
}

/** Asks before something is removed or forgotten for good. */
@Composable
internal fun ConfirmRemove(title: String, body: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    ConfirmSheet(title = title, message = body, confirmLabel = action, tone = Tone.Critical, onConfirm = onConfirm, onDismiss = onDismiss)
}

/** The background of a code or markdown well inside a card. */
@Composable
internal fun Modifier.codeWell(): Modifier =
    background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium).padding(Spacing.md)

/** The steps of Add an MCP server, saved as a string so they survive rotation. */
internal object McpStep {
    const val PICK = "pick"
    const val CUSTOM = "custom"
    /** The service picker (Add a service). */
    const val SERVICES = "services"
    private const val TEMPLATE = "template:"
    private const val SERVICE = "service:"

    /** A service template's setup sheet, with [address] filled in (Replace key) or empty. */
    fun service(id: String, address: String = "") = "$SERVICE$id\n$address"

    /** The service template id and address of a [service] step. */
    fun serviceId(step: String?): Pair<String, String>? =
        step?.takeIf { it.startsWith(SERVICE) }?.removePrefix(SERVICE)?.let { it.substringBefore('\n') to it.substringAfter('\n', "") }

    fun template(id: String) = TEMPLATE + id

    fun templateId(step: String?): String? = step?.takeIf { it.startsWith(TEMPLATE) }?.removePrefix(TEMPLATE)
}
