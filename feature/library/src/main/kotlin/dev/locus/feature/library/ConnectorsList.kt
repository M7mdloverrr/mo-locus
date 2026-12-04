package dev.locus.feature.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.home.Connector
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.KeyState
import dev.locus.core.designsystem.AddRow
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.CodeTextStyle
import dev.locus.core.designsystem.ExpandableRow
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.asString
import dev.locus.core.ui.descriptionText
import dev.locus.core.ui.displayName

// Library → Connectors: the tab's state and view-model actions, its sign-in banner and its rows
// (ConnectorsTab in LibraryScreen.kt puts them together; ConnectorSheets.kt has what the rows open).

/**
 * [ConnectorsTab]'s own state: which connector's key, removal, tool review or Home Assistant rules is
 * open. [ConnectorsTab] creates each value, so its saved-state key stays there; this reads and writes
 * them for the tab's parts.
 */
@androidx.compose.runtime.Stable
internal data class ConnectorsTabState(
    private val secretForState: androidx.compose.runtime.MutableState<Pair<ConnectorEntry, String>?>,
    private val removingState: androidx.compose.runtime.MutableState<ConnectorEntry?>,
    private val reviewingToolsState: androidx.compose.runtime.MutableState<String?>,
    private val editingRulesState: androidx.compose.runtime.MutableState<String?>,
) {
    var secretFor by secretForState
    var removing by removingState
    var reviewingTools by reviewingToolsState
    var editingRules by editingRulesState
}

/** What the Connectors tab asks of [LibraryViewModel]: its parts get these, not the view model. */
internal class ConnectorActions(
    val cancelSignIn: () -> Unit,
    val dismissSignIn: () -> Unit,
    val startLocalMcp: (String) -> Unit,
    val stopLocalMcp: (String) -> Unit,
    val approveConnector: (String) -> Unit,
    val rejectConnector: (String) -> Unit,
    val signIn: (id: String, name: String) -> Unit,
    val confirmKey: (String) -> Unit,
    val resetServiceSetup: () -> Unit,
    val testService: (dev.locus.core.data.connectors.ConnectorTemplate, String, String, String) -> Unit,
    val addService: (dev.locus.core.data.connectors.ConnectorTemplate, String, String, String) -> Unit,
    val testHomeAssistant: (String, String) -> Unit,
    val addHomeAssistant: (String, Boolean, String, Connector.HomeAssistantRules) -> Unit,
    val setHomeAssistantRules: (String, Connector.HomeAssistantRules) -> Unit,
    val addMcpTemplate: (dev.locus.core.data.mcp.McpTemplate, String, String?, List<Pair<String, String>>, Boolean) -> Unit,
    val addMcpServer: (name: String, url: String, token: String?) -> Unit,
    val addLocalMcpServer: (name: String, command: String, args: List<String>, env: List<Pair<String, String>>) -> Unit,
    val setSecret: (connectorId: String, name: String, value: String) -> Unit,
    val approveTools: (String) -> Unit,
    val removeConnector: (String) -> Unit,
)

internal fun LibraryViewModel.connectorActions() = ConnectorActions(
    cancelSignIn = ::cancelSignIn,
    dismissSignIn = ::dismissSignIn,
    startLocalMcp = ::startLocalMcp,
    stopLocalMcp = ::stopLocalMcp,
    approveConnector = ::approveConnector,
    rejectConnector = ::rejectConnector,
    signIn = ::signIn,
    confirmKey = ::confirmKey,
    resetServiceSetup = ::resetServiceSetup,
    testService = ::testService,
    addService = ::addService,
    testHomeAssistant = ::testHomeAssistant,
    addHomeAssistant = ::addHomeAssistant,
    setHomeAssistantRules = ::setHomeAssistantRules,
    addMcpTemplate = ::addMcpTemplate,
    addMcpServer = ::addMcpServer,
    addLocalMcpServer = ::addLocalMcpServer,
    setSecret = ::setSecret,
    approveTools = ::approveTools,
    removeConnector = ::removeConnector,
)

/** The remote MCP servers already in use (their sign-in or key in place), whose tools are checked for changes. */
internal fun remoteMcpInUse(connectors: List<ConnectorEntry>): List<String> =
    connectors.filter { it.connector.kind == "mcp" && it.connector.local == null && !it.draft && (it.hasSecret || it.connector.auth.type == "none") }
        .map { it.connector.id }

/** An MCP sign-in in progress (Cancel) or one that failed (OK). */
@Composable
internal fun SignInBanner(status: SignInStatus, actions: ConnectorActions) {
    when (status) {
        is SignInStatus.Working -> Banner(
            stringResource(R.string.library_connectors_signing_in_body, status.label),
            Tone.Live,
            Modifier.padding(bottom = Spacing.md),
            title = stringResource(R.string.library_connectors_signing_in_title),
        ) { TextButton(onClick = actions.cancelSignIn) { Text(stringResource(R.string.library_action_cancel)) } }
        is SignInStatus.Failed -> Banner(status.message.asString(), Tone.Critical, Modifier.padding(bottom = Spacing.md), title = status.title.asString()) {
            TextButton(onClick = actions.dismissSignIn) { Text(stringResource(R.string.library_action_ok)) }
        }
    }
}

/** Every connector, local MCP servers and the rest, then Add a service and Add an MCP server. */
@Composable
internal fun ConnectorGroup(
    connectors: List<ConnectorEntry>,
    toolChanges: Map<String, List<dev.locus.core.data.mcp.PendingTool>>,
    ui: ConnectorsTabState,
    onAddingMcp: (String?) -> Unit,
    actions: ConnectorActions,
) {
    CardGroup {
        connectors.forEachIndexed { i, entry ->
            if (i > 0) GroupDivider(inset = Insets.iconRow)
            val c = entry.connector
            if (c.local != null) {
                LocalMcpRow(
                    entry,
                    onAddSecret = { name -> ui.secretFor = entry to name },
                    onStart = { actions.startLocalMcp(c.id) },
                    onStop = { actions.stopLocalMcp(c.id) },
                    onApprove = { actions.approveConnector(c.id) },
                    onReject = { actions.rejectConnector(c.id) },
                    onRemove = { ui.removing = entry },
                    toolChanges = toolChanges[c.id].orEmpty(),
                    onReviewTools = { ui.reviewingTools = c.id },
                )
            } else {
                ConnectorRow(entry, toolChanges[c.id].orEmpty(), ui, onAddingMcp, actions)
            }
        }
        if (connectors.isNotEmpty()) GroupDivider(inset = Insets.iconRow)
        AddRow(stringResource(R.string.library_connectors_add_service), LocusIcons.Add) { onAddingMcp(McpStep.SERVICES) }
        GroupDivider(inset = Insets.iconRow)
        AddRow(stringResource(R.string.library_connectors_add_mcp), LocusIcons.Add) { onAddingMcp(McpStep.PICK) }
    }
}

/** A connector or remote MCP server: what it is, where it talks to, its operations and its actions. */
@Composable
private fun ConnectorRow(
    entry: ConnectorEntry,
    pending: List<dev.locus.core.data.mcp.PendingTool>,
    ui: ConnectorsTabState,
    onAddingMcp: (String?) -> Unit,
    actions: ConnectorActions,
) {
    val c = entry.connector
    ExpandableRow(
        title = c.displayName(LocalResources.current),
        subtitle = connectorSubtitle(c),
        leading = { ConnectorTile(c) },
        badge = connectorBadge(entry, pending),
        startExpanded = entry.draft || pending.isNotEmpty(),
    ) {
        if (pending.isNotEmpty()) ToolChangesBanner(pending, onReview = { ui.reviewingTools = c.id })
        Text(c.descriptionText(LocalResources.current), style = LocusType.rowSupporting)
        SupportingText(stringResource(R.string.library_connectors_only_talks_to, c.host))
        c.operations.forEach { op ->
            Text(
                stringResource(operationLabel(op.sideEffect), op.method.uppercase(), op.path, op.name),
                style = CodeTextStyle,
            )
        }
        connectorKeyNote(LocalResources.current, entry)?.let { Text(it, style = LocusType.supporting) }
        ConnectorRowActions(entry, ui, onAddingMcp, actions)
    }
}

/** An MCP server's host, or a connector's host and how many operations it has. */
@Composable
private fun connectorSubtitle(c: Connector): String =
    if (c.kind == "mcp") stringResource(R.string.library_connectors_subtitle_mcp, c.host)
    else pluralStringResource(R.plurals.library_connectors_subtitle_operations, c.operations.size, c.host, c.operations.size)

/** What a connector row waits for, most pressing first; null when nothing. */
@Composable
private fun connectorBadge(entry: ConnectorEntry, pending: List<dev.locus.core.data.mcp.PendingTool>): String? = when {
    entry.draft -> stringResource(R.string.library_badge_needs_review)
    pending.isNotEmpty() -> toolChangesBadge(pending)
    !entry.hasSecret && entry.connector.auth.type == "oauth" -> stringResource(R.string.library_connectors_badge_sign_in)
    entry.key == KeyState.Unconfirmed -> stringResource(R.string.library_connectors_badge_confirm_key)
    !entry.hasSecret -> stringResource(R.string.library_connectors_badge_needs_key)
    else -> null
}

/** How an operation's line reads for its side effect. */
private fun operationLabel(sideEffect: String): Int = when (sideEffect) {
    "read" -> R.string.library_connectors_op_read
    "destructive" -> R.string.library_connectors_op_destructive
    "outward" -> R.string.library_connectors_op_outward
    else -> R.string.library_connectors_op_writes
}

/** A connector row's buttons: sign in or its key, Home Assistant's rules, then review or Remove. */
@Composable
private fun ConnectorRowActions(entry: ConnectorEntry, ui: ConnectorsTabState, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    val c = entry.connector
    // Actions wrap to a second line at a large font instead of running off the card.
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm, Alignment.End), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        if (c.auth.type == "oauth") {
            if (!entry.draft) TextButton(onClick = { actions.signIn(c.id, c.name) }) { Text(stringResource(if (entry.hasSecret) R.string.library_connectors_sign_in_again else R.string.library_connectors_sign_in)) }
        } else if (c.auth.type != "none") {
            if (entry.key == KeyState.Unconfirmed) TextButton(onClick = { actions.confirmKey(c.id) }) { Text(stringResource(R.string.library_connectors_use_for_host, c.host)) }
            val fromTemplate = dev.locus.core.data.connectors.ConnectorTemplates.byId(c.template)?.takeIf { c.kind == "http" && !entry.draft }
            TextButton(onClick = { if (fromTemplate != null) onAddingMcp(McpStep.service(fromTemplate.id, fromTemplate.addressOf(c.baseUrl))) else ui.secretFor = entry to c.auth.secret }) {
                Text(stringResource(if (entry.hasSecret || entry.key == KeyState.Unconfirmed) R.string.library_connectors_replace_key else R.string.library_connectors_add_key))
            }
        }
        if (!entry.draft && dev.locus.core.data.mcp.HomeAssistantSafety.applies(c)) {
            TextButton(onClick = { ui.editingRules = c.id }) { Text(stringResource(R.string.library_connectors_what_always_asks)) }
        }
        if (entry.draft) {
            OutlinedButton(onClick = { actions.rejectConnector(c.id) }) { Text(stringResource(R.string.library_action_reject)) }
            Button(onClick = { actions.approveConnector(c.id) }) { Text(stringResource(R.string.library_action_approve)) }
        } else {
            TextButton(onClick = { ui.removing = entry }) { Text(stringResource(R.string.library_action_remove), color = Locus.colors.critical) }
        }
    }
}
