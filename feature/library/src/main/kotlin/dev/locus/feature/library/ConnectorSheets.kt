package dev.locus.feature.library

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.data.mcp.McpTemplates
import dev.locus.core.data.mcp.SavedKeys
import dev.locus.core.data.repository.ConnectorEntry
import dev.locus.core.data.repository.Library
import dev.locus.core.designsystem.LocalNetworkNote
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.PasswordField
import dev.locus.core.designsystem.Segmented
import dev.locus.core.ui.displayName

// Library → Connectors: the sheets the tab's buttons open, in the order ConnectorsTab (LibraryScreen.kt)
// composes them.

/** Add an MCP server's catalogue and Add a service's picker. */
@Composable
internal fun AddPickerSheets(addingMcp: String?, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    if (addingMcp == McpStep.PICK) {
        McpTemplatePicker(
            onPick = { onAddingMcp(McpStep.template(it.id)) },
            onCustom = { onAddingMcp(McpStep.CUSTOM) },
            onDismiss = { onAddingMcp(null) },
        )
    }
    if (addingMcp == McpStep.SERVICES) {
        ServicePicker(
            onPickService = { actions.resetServiceSetup(); onAddingMcp(McpStep.service(it.id)) },
            onPickMcp = { actions.resetServiceSetup(); onAddingMcp(McpStep.template(it.id)) },
            onDismiss = { onAddingMcp(null) },
        )
    }
}

/** What the service and Home Assistant setup sheets share: the setup's progress and the local-network question. */
internal class ServiceSetupHost(val setup: ServiceSetup, val localNetwork: dev.locus.core.designsystem.LocalNetworkGate)

/** A service template's setup sheet, or Home Assistant's (a self-hosted MCP template). */
@Composable
internal fun ServiceSetupSheets(addingMcp: String?, host: ServiceSetupHost, onAddingMcp: (String?) -> Unit, actions: ConnectorActions) {
    val setup = host.setup
    McpStep.serviceId(addingMcp)?.let { (id, address) ->
        dev.locus.core.data.connectors.ConnectorTemplates.byId(id)?.let { template ->
            ServiceTemplateSheet(
                template,
                setup = setup,
                localNetwork = host.localNetwork,
                initialAddress = address,
                onTest = { a, u, k -> actions.testService(template, a, u, k) },
                onAdd = { a, u, k -> actions.addService(template, a, u, k) },
                onEdited = { if (setup.result != null || setup.error != null) actions.resetServiceSetup() },
                onDismiss = { actions.resetServiceSetup(); onAddingMcp(null) },
            )
        }
    }
    McpStep.templateId(addingMcp)?.let(McpTemplates::byId)?.takeIf { it.selfHosted != null }?.let { template ->
        HomeAssistantSheet(
            template,
            setup = setup,
            localNetwork = host.localNetwork,
            onTest = { a, t -> actions.testHomeAssistant(a, t) },
            onAdd = { a, full, t, rules -> actions.addHomeAssistant(a, full, t, rules) },
            onEdited = { if (setup.result != null || setup.error != null) actions.resetServiceSetup() },
            onDismiss = { actions.resetServiceSetup(); onAddingMcp(null) },
        )
    }
}

/** What always asks for the Home Assistant server being edited; closes itself once the server is gone. */
@Composable
internal fun HomeRulesHost(library: Library, ui: ConnectorsTabState, actions: ConnectorActions) {
    ui.editingRules?.let { id ->
        library.connectors.firstOrNull { it.connector.id == id }?.connector?.let { c ->
            HomeRulesSheet(c, onSave = { actions.setHomeAssistantRules(id, it); ui.editingRules = null }, onDismiss = { ui.editingRules = null })
        } ?: run { ui.editingRules = null }
    }
}

/** An MCP template's sheet (not a self-hosted one): its address, key or sign-in, and variables. */
@Composable
internal fun McpTemplateHost(
    addingMcp: String?,
    library: Library,
    localNetwork: dev.locus.core.designsystem.LocalNetworkGate,
    onAddingMcp: (String?) -> Unit,
    actions: ConnectorActions,
) {
    McpStep.templateId(addingMcp)?.let(McpTemplates::byId)?.takeIf { it.selfHosted == null }?.let { template ->
        McpTemplateSheet(
            template,
            linuxInstalled = library.linuxInstalled,
            // Only the name of a built-in whose saved key fits this server; the key itself stays in the vault.
            savedKeyFrom = SavedKeys.source(template)?.takeIf { it.id in library.savedIntegrationKeys },
            onAdd = { form ->
                val (url, key, env) = Triple(form.url, form.key, form.envPairs())
                val saved = form.useSavedKey
                // Adding connects right away (to sign in), so a local-network address asks first.
                if (template.local != null) actions.addMcpTemplate(template, url, key, env, false)
                else localNetwork.run(url) { actions.addMcpTemplate(template, url, key.takeUnless { saved }, env, saved) }
                onAddingMcp(null)
            },
            onDismiss = { onAddingMcp(null) },
        )
    }
}

/** The custom server form's values; [ConnectorsTab] saves each, so they survive rotation. */
@androidx.compose.runtime.Stable
internal class CustomMcpForm(
    localState: androidx.compose.runtime.MutableIntState,
    nameState: androidx.compose.runtime.MutableState<String>,
    urlState: androidx.compose.runtime.MutableState<String>,
    tokenState: androidx.compose.runtime.MutableState<String>,
    /** The Local (Linux) server's command, arguments and variables. */
    val local: LocalMcpForm,
) {
    /** 0: Remote (HTTP), 1: Local (Linux). */
    var mode by localState
    var name by nameState
    var url by urlState
    var token by tokenState
}

/** Add an MCP server's Custom server: a remote one by address, or a local one by command. */
@Composable
internal fun CustomMcpSheet(
    custom: CustomMcpForm,
    linuxInstalled: Boolean,
    localNetwork: dev.locus.core.designsystem.LocalNetworkGate,
    onAddingMcp: (String?) -> Unit,
    actions: ConnectorActions,
) {
    val form = custom.local
    val res = LocalResources.current
    LocusSheet(
        title = stringResource(R.string.library_connectors_add_mcp),
        subtitle = stringResource(if (custom.mode == 0) R.string.library_connectors_custom_subtitle_remote else R.string.library_connectors_custom_subtitle_local),
        onDismiss = { onAddingMcp(null) },
        action = stringResource(R.string.library_action_add),
        actionEnabled = custom.name.isNotBlank() && if (custom.mode == 0) (custom.url.startsWith("https://") || custom.url.startsWith("http://")) && custom.url.length > 10 else form.isValid,
        onAction = {
            if (custom.mode == 0) {
                val (n, u, t) = Triple(custom.name, custom.url, custom.token.ifBlank { null })
                // Adding connects right away (to ask whether the server needs a sign-in).
                localNetwork.run(u) { actions.addMcpServer(n, u, t) }
            } else {
                actions.addLocalMcpServer(custom.name, form.command, form.argList(), form.envPairs())
            }
            onAddingMcp(null)
        },
    ) {
        Segmented(listOf(stringResource(R.string.library_connectors_custom_remote), stringResource(R.string.library_connectors_custom_local)), selected = custom.mode, onSelect = { custom.mode = it }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(custom.name, { custom.name = it }, label = { Text(stringResource(R.string.library_connectors_custom_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (custom.mode == 0) {
            RemoteMcpFields(custom, localNetwork)
        } else {
            LocalMcpFields(form, linuxInstalled = linuxInstalled, onExample = { ex -> form.command = ex.command; if (custom.name.isBlank()) custom.name = ex.nameIn(res) })
        }
    }
}

/** A remote custom server's address (with the cleartext and local-network notes) and its token. */
@Composable
private fun ColumnScope.RemoteMcpFields(custom: CustomMcpForm, localNetwork: dev.locus.core.designsystem.LocalNetworkGate) {
    OutlinedTextField(custom.url, { custom.url = it.trim() }, label = { Text(stringResource(R.string.library_connectors_custom_url)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    // Plain http:// is meant for servers on this phone or the home network; say so for anything else.
    if (dev.locus.core.model.LocalNetwork.cleartextWarning(custom.url) != null) {
        Text(stringResource(R.string.library_connectors_custom_cleartext), style = LocusType.supporting, color = MaterialTheme.colorScheme.error)
    }
    LocalNetworkNote(custom.url, localNetwork)
    PasswordField(
        custom.token, { custom.token = it.trim() }, label = stringResource(R.string.library_connectors_custom_token), supportingText = stringResource(R.string.library_connectors_custom_token_hint),
    )
}

/** Sets a connector's key or a local server's variable: [target] is the connector and the secret's name; [ConnectorsTab] saves [value]. */
@Composable
internal fun KeySheet(
    target: Pair<ConnectorEntry, String>,
    value: String,
    onValueChange: (String) -> Unit,
    ui: ConnectorsTabState,
    actions: ConnectorActions,
) {
    val (entry, secretName) = target
    LocusSheet(
        title = stringResource(R.string.library_connectors_key_title, entry.connector.displayName(LocalResources.current)),
        subtitle = if (entry.connector.local != null) stringResource(R.string.library_connectors_key_subtitle_local)
        else stringResource(R.string.library_connectors_key_subtitle_remote, entry.connector.host),
        onDismiss = { ui.secretFor = null },
        action = stringResource(R.string.library_action_save),
        actionEnabled = value.isNotBlank(),
        onAction = { actions.setSecret(entry.connector.id, secretName, value); ui.secretFor = null },
    ) {
        PasswordField(value, onValueChange, label = secretName)
    }
}

/** The tool changes of the connector under review; closes itself once nothing is left to review. */
@Composable
internal fun ToolReviewHost(
    library: Library,
    toolChanges: Map<String, List<dev.locus.core.data.mcp.PendingTool>>,
    ui: ConnectorsTabState,
    actions: ConnectorActions,
) {
    ui.reviewingTools?.let { id ->
        val pending = toolChanges[id].orEmpty()
        val name = library.connectors.firstOrNull { it.connector.id == id }?.connector?.name ?: id
        // Approved (or the server changed back) while open: nothing left to review.
        if (pending.isEmpty()) {
            ui.reviewingTools = null
        } else {
            McpToolChangesSheet(name, pending, onApprove = { actions.approveTools(id); ui.reviewingTools = null }, onDismiss = { ui.reviewingTools = null })
        }
    }
}

/** Confirms removing [entry], saying what goes with it. */
@Composable
internal fun RemoveConnectorSheet(entry: ConnectorEntry, ui: ConnectorsTabState, actions: ConnectorActions) {
    val c = entry.connector
    ConfirmRemove(
        title = stringResource(R.string.library_connectors_remove_title, c.displayName(LocalResources.current)),
        body = stringResource(
            when {
                c.local != null -> R.string.library_connectors_remove_body_local
                c.kind == "mcp" -> R.string.library_connectors_remove_body_mcp
                else -> R.string.library_connectors_remove_body_connector
            },
        ),
        action = stringResource(R.string.library_action_remove),
        onDismiss = { ui.removing = null },
        onConfirm = { actions.removeConnector(c.id); ui.removing = null },
    )
}
