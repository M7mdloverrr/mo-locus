package dev.locus.core.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.data.repository.ModelList
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ChipFlow
import dev.locus.core.designsystem.ChipVariant
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.InlineSpinner
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ModelLogo
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Sizes
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.SwitchRow
import dev.locus.core.designsystem.cardSegment
import dev.locus.core.llm.Fit
import dev.locus.core.llm.ModelCapabilityResolver
import dev.locus.core.llm.ModelCatalogIndex
import dev.locus.core.llm.RemoteModel
import dev.locus.core.llm.Support
import dev.locus.core.model.PickerChange
import dev.locus.core.model.PickerChoice
import dev.locus.core.model.PickerModels

/**
 * "Models in the picker" (docs/design/model-picker.md): the provider's whole list with search and quick filters,
 * a tick per model for whether the model sheet lists it, and the switch to list every model. Shared by the
 * model sheet's "Add models" and Settings → Models → the provider. Changes apply at once.
 */
@Composable
fun ModelBrowserSheet(
    provider: BrowserProvider,
    list: ModelList?,
    choice: PickerChoice,
    catalog: ModelCatalogIndex?,
    onChange: (PickerChange) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var filterNames by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val models = (list as? ModelList.Loaded)?.models
    val rows = remember(models, choice, provider, catalog) {
        browserRows(models, choice, provider.default) { id, listed ->
            val known = catalog?.lookup(provider.baseUrl, provider.format, id)
            val caps = ModelCapabilityResolver.resolve(provider.format, provider.baseUrl, id, listed, known, provider.contextWindow?.takeIf { id == provider.default })
            caps to isFreeModel(id, known?.price)
        }
    }
    val offered = remember(rows, choice) { browserFilters(rows, choice) }
    // A filter no longer offered (its last model went) stops applying.
    val filters = filterNames.mapNotNull { n -> BrowserFilter.entries.firstOrNull { it.name == n } }.filter { it in offered }.toSet()
    val shown = remember(rows, query, filters) { filterBrowserRows(rows, query, filters) }

    LocusSheet(
        title = stringResource(R.string.ui_models_browser_title),
        subtitle = providerName(provider.name),
        onDismiss = onDismiss,
        modifier = modifier,
        action = stringResource(R.string.ui_models_browser_done),
        onAction = onDismiss,
        scrollable = false,
    ) {
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = Spacing.xxl)) {
            browserHeader(
                count = { browserCount(models, choice, provider.default) },
                all = choice.all,
                query = query,
                onQuery = { query = it },
                offered = offered,
                filters = filters,
                onFilter = { f -> filterNames = if (f in filters) filterNames - f.name else filterNames + f.name },
                onChange = onChange,
            )
            listState(list, onRetry)
            if (rows.isNotEmpty() && shown.isEmpty()) spaced("nomatch") { SectionNote(stringResource(R.string.ui_models_browser_no_match)) }
            itemsIndexed(shown, key = { _, r -> "m-${r.id}" }) { i, r ->
                // One card of rows, as in the model sheet: segments with a divider between them.
                Column(Modifier.cardSegment(i, shown.size)) {
                    if (i > 0) GroupDivider()
                    BrowserModelRow(r, onToggle = { on -> onChange(if (on) PickerChange.Add(r.id) else PickerChange.Remove(r.id)) })
                }
            }
        }
    }
}

/** An item with the browser's gap under it; the model rows that follow sit together as one card. */
private fun LazyListScope.spaced(key: String, content: @Composable () -> Unit) =
    item(key = key) { Column(Modifier.padding(bottom = Spacing.sm)) { content() } }

/** The browser's top: the List every model switch, the count, search and the quick filters. */
private fun LazyListScope.browserHeader(
    count: @Composable () -> String,
    all: Boolean,
    query: String,
    onQuery: (String) -> Unit,
    offered: List<BrowserFilter>,
    filters: Set<BrowserFilter>,
    onFilter: (BrowserFilter) -> Unit,
    onChange: (PickerChange) -> Unit,
) {
    spaced("all") {
        CardGroup {
            SwitchRow(
                title = stringResource(R.string.ui_models_browser_all_title),
                subtitle = stringResource(R.string.ui_models_browser_all_subtitle),
                checked = all,
                onCheckedChange = { onChange(PickerChange.ShowAll(it)) },
            )
        }
    }
    spaced("count") { SupportingText(count(), Modifier.padding(horizontal = Spacing.xs)) }
    spaced("search") { SearchField(query, onQueryChange = onQuery, placeholder = stringResource(R.string.ui_models_browser_search)) }
    if (offered.isNotEmpty()) spaced("filters") {
        ChipFlow {
            offered.forEach { f ->
                LocusChip(filterLabel(f), variant = ChipVariant.Filter, selected = f in filters, onClick = { onFilter(f) })
            }
        }
    }
}

/** Loading, failed (with Try again) or an empty list; nothing for a loaded list with models. */
private fun LazyListScope.listState(list: ModelList?, onRetry: () -> Unit) {
    when (list) {
        null, ModelList.Loading -> spaced("loading") {
            Row(Modifier.fillMaxWidth().padding(vertical = Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                InlineSpinner()
                SupportingText(stringResource(R.string.ui_models_browser_loading), Modifier.padding(start = Spacing.sm))
            }
        }
        is ModelList.Failed -> spaced("failed") {
            // What went wrong and what still holds, with the way to try again, as the design system says a failure.
            dev.locus.core.designsystem.Banner(
                text = stringResource(R.string.ui_models_browser_failed_note),
                tone = dev.locus.core.designsystem.Tone.Caution,
                title = stringResource(R.string.ui_models_browser_failed, list.message),
                actionsBelow = true,
            ) {
                TextButton(onClick = onRetry) { Text(stringResource(dev.locus.core.designsystem.R.string.common_try_again)) }
            }
        }
        is ModelList.Loaded -> if (list.models.isEmpty()) spaced("empty") { SectionNote(stringResource(R.string.ui_models_browser_empty_list)) }
    }
}

/** "12 of 534 models in the picker" once the list is known; "12 models chosen" before. */
@Composable
private fun browserCount(models: List<RemoteModel>?, choice: PickerChoice, default: String): String {
    val ids = models?.map { it.id }
    val chosen = (choice.chosen + default).filter { it.isNotBlank() }.distinct().size
    return when {
        ids != null -> {
            val total = ids.distinct().size
            pluralStringResource(R.plurals.ui_models_browser_count, total, PickerModels.shownCount(choice, ids, default), total)
        }
        choice.all -> stringResource(R.string.ui_models_browser_all_count)
        else -> pluralStringResource(R.plurals.ui_models_browser_chosen, chosen, chosen)
    }
}

@Composable
private fun filterLabel(f: BrowserFilter): String = stringResource(
    when (f) {
        BrowserFilter.YOURS -> R.string.ui_models_browser_filter_yours
        BrowserFilter.TOOLS -> R.string.ui_models_browser_filter_tools
        BrowserFilter.VISION -> R.string.ui_models_browser_filter_vision
        BrowserFilter.LONG_CONTEXT -> R.string.ui_models_browser_filter_long
        BrowserFilter.FREE -> R.string.ui_models_browser_filter_free
    },
)

/** A model with its tick: the whole row toggles it, and TalkBack reads it as a checkbox with what it means. */
@Composable
private fun BrowserModelRow(row: BrowserRow, onToggle: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val state = stringResource(if (row.chosen) R.string.ui_models_browser_in_picker else R.string.ui_models_browser_not_in_picker)
    val subtitle = listOfNotNull(
        row.detail ?: row.id.takeIf { it != row.title },
        stringResource(R.string.ui_models_browser_default).takeIf { row.isDefault },
        stringResource(R.string.ui_models_browser_unlisted).takeIf { !row.listed && !row.isDefault },
    ).joinToString(" · ").ifEmpty { null }
    val chips = listOfNotNull(
        row.caps.contextWindow?.let { Fit.tokensLabel(it) },
        stringResource(R.string.ui_models_browser_filter_tools).takeIf { row.caps.tools == Support.YES },
        stringResource(R.string.ui_models_browser_filter_vision).takeIf { row.caps.vision == Support.YES },
        stringResource(R.string.ui_models_browser_filter_free).takeIf { row.free },
    )
    Row(
        modifier.fillMaxWidth()
            .heightIn(min = Sizes.row)
            // The default is always listed, so its tick can't be cleared.
            .toggleable(value = row.chosen, enabled = !row.isDefault, role = Role.Checkbox, onValueChange = onToggle)
            .semantics { stateDescription = state }
            .padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.sm, bottom = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModelLogo(row.id, size = IconSize.tileSmall)
        Column(Modifier.weight(1f).padding(horizontal = Spacing.md)) {
            Text(row.title, style = LocusType.rowTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) SupportingText(subtitle, maxLines = 2)
            if (chips.isNotEmpty()) ChipFlow { chips.forEach { LocusChip(it) } }
        }
        Checkbox(checked = row.chosen, onCheckedChange = null, enabled = !row.isDefault)
    }
}
