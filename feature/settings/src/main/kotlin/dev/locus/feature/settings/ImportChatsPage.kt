package dev.locus.feature.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.Insets
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.model.ChatImportSource

/**
 * The import flow as every page that offers it runs it (Backup & restore, and its own page): the system's
 * file picker and the sheet that reads, previews and imports. Returns what opens the picker.
 */
@Composable
internal fun rememberImportChatsFlow(imports: ImportChatsViewModel): () -> Unit {
    val state by imports.state.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    // Exports are zips, or the conversations JSON on its own; several at once for Claude's split download.
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { imports.picked(it) }
    val pick = { picker.launch(arrayOf("*/*")) }
    ImportChatsSheet(
        step = state.step,
        onChoose = imports::choose,
        onImport = { imports.import(importTexts(resources)) },
        onCancel = imports::cancel,
        onClose = imports::close,
        onChooseAnother = { imports.close(); pick() },
    )
    return pick
}

/**
 * Settings → Backup & restore → Import from ChatGPT or Claude: the import on a page of its own, opened
 * from onboarding's Done step and Home's setup card (docs/design/import-chats.md). It says how to get
 * the export first, since someone arriving from setup may not have it yet; the import itself is the one
 * Backup & restore runs.
 */
@Composable
internal fun ImportChatsRoute(
    onBack: () -> Unit,
    onSuggestMemories: () -> Unit = {},
    imports: ImportChatsViewModel = hiltViewModel(),
) {
    val state by imports.state.collectAsStateWithLifecycle()
    val pick = rememberImportChatsFlow(imports)
    ImportChatsPage(state, onBack, onImport = pick, onDismissOutcome = imports::dismissOutcome, onSuggestMemories = onSuggestMemories)
}

@Composable
internal fun ImportChatsPage(
    state: ImportChatsUiState,
    onBack: () -> Unit,
    onImport: () -> Unit,
    onDismissOutcome: () -> Unit = {},
    onSuggestMemories: () -> Unit = {},
) {
    SettingsPageScaffold(stringResource(R.string.settings_import_title), onBack) {
        item { SectionLabel(stringResource(R.string.settings_import_get_section), SectionPadding) }
        item {
            CardGroup {
                ListRow(
                    ChatImportSource.CHATGPT.displayName,
                    subtitle = stringResource(R.string.settings_import_get_chatgpt),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { ProviderBadge(ChatImportSource.CHATGPT.displayName, "", onDevice = false, model = "gpt") },
                )
                GroupDivider(inset = Insets.iconRow)
                ListRow(
                    ChatImportSource.CLAUDE.displayName,
                    subtitle = stringResource(R.string.settings_import_get_claude),
                    subtitleMaxLines = Int.MAX_VALUE,
                    leading = { ProviderBadge(ChatImportSource.CLAUDE.displayName, "", onDevice = false, model = "claude") },
                )
            }
        }
        item { SectionNote(stringResource(R.string.settings_import_get_note), NotePadding) }
        importChatsSection(state, enabled = true, onImport = onImport, onDismissOutcome = onDismissOutcome, onSuggestMemories = onSuggestMemories)
    }
}
