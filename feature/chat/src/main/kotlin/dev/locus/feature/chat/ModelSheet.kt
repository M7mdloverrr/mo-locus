package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.locus.core.data.repository.ModelList
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.LocusCard
import dev.locus.core.designsystem.LocusChip
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ModelLogo
import dev.locus.core.designsystem.ProviderBadge
import dev.locus.core.designsystem.SearchField
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.SectionNote
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.StatusDot
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.asString
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PickerChange
import dev.locus.core.ui.providerName

/**
 * Pick the model for this chat: one search over every provider, favourites and recent picks on
 * top, then each provider's models ("your models" where the provider's list is long,
 * docs/design/model-picker.md; search still finds the rest). Rows show the model's logo, its display
 * name where the provider (or the catalogue) has one, and what's known of its context window and
 * abilities. "Add models" opens the provider's whole list ([dev.locus.core.ui.ModelBrowserSheet]).
 */
@Composable
internal fun ModelSheet(
    state: ComposerSettings,
    onPick: (providerId: String, model: String?) -> Unit,
    onOpen: () -> Unit,
    onToggleFavorite: (ModelRef) -> Unit,
    onEnableCatalog: () -> Unit,
    onDismiss: () -> Unit,
    /** "Your models": add or remove one of a provider's models, or list them all. */
    onChangeModels: (providerId: String, PickerChange) -> Unit = { _, _ -> },
    /** Load a provider's list again after it failed. */
    onRetryModels: (providerId: String) -> Unit = {},
    /**
     * Compare models (docs/design/compare-models.md): the sheet picks the second model for the next send instead
     * of the chat's model. The chat's own model and models known not to serve the chat can't be picked, and the
     * current second model is the one marked.
     */
    compare: Boolean = false,
    /** In [compare] mode with a second model picked: Stop comparing. */
    onClearCompare: (() -> Unit)? = null,
    /**
     * Plan mode's "Run with" (docs/design/plan-run.md): the sheet picks the model the waiting plan runs on. The
     * chat's own model can be picked (it's the default); models known not to serve the chat can't.
     */
    planRun: Boolean = false,
) {
    // Both pick a model for something other than the chat itself, with the same requirements.
    val other = compare || planRun
    LaunchedEffect(Unit) { onOpen() }
    val current = state.provider
    val picker = state.picker
    var query by rememberSaveable { mutableStateOf("") }
    // Only the chat's provider starts open; the rest open on tap (or all while searching).
    var expanded by rememberSaveable { mutableStateOf(listOfNotNull(current?.id)) }
    // The provider whose whole list is open over the sheet ("Add models"), if any.
    var browsing by rememberSaveable { mutableStateOf<String?>(null) }
    val searching = query.isNotBlank()
    val sections = remember(state.providers, picker, current?.id, state.controls, query, compare, planRun) {
        val catalog = picker.catalog
        val built = buildModelPicker(
            providers = state.providers,
            lists = picker.lists,
            currentProviderId = current?.id,
            controls = state.controls,
            favorites = picker.favorites,
            recents = picker.recents,
            query = query,
            catalog = { p, id -> catalog?.lookup(p.baseUrl, p.format, id) },
            needs = if (other) compareNeeds(picker.needs, state.controls.chatOnly) else picker.needs,
            yours = picker.yours,
            // The second model or the plan's stays listed under its provider, like the chat's own.
            keep = when {
                compare -> state.controls.compare?.ref
                planRun -> state.controls.planRun?.ref
                else -> null
            },
        )
        when {
            compare -> built.forCompare(state.controls.compare?.ref)
            planRun -> built.forPlanRun(state.controls.planRun?.ref)
            else -> built
        }
    }
    // A pick of the provider's default stores no override, so the chat follows the default.
    val pick = { row: PickerRow -> onPick(row.ref.providerId, row.id) }

    LocusSheet(
        title = stringResource(
            when {
                compare -> R.string.chat_compare_sheet_title
                planRun -> R.string.chat_plan_run_sheet_title
                else -> R.string.chat_modelsheet_title
            },
        ),
        subtitle = stringResource(
            when {
                compare -> R.string.chat_compare_sheet_subtitle
                planRun -> R.string.chat_plan_run_sheet_subtitle
                else -> R.string.chat_modelsheet_subtitle
            },
        ),
        onDismiss = onDismiss,
    ) {
        if (compare) CompareSheetHeader(onClearCompare)
        if (planRun) PlanRunSheetHeader()
        SearchField(query, onQueryChange = { query = it }, placeholder = stringResource(R.string.chat_modelsheet_search), modifier = Modifier.padding(vertical = Spacing.xs))
        val anyChatOnly = sections.any { s -> s.rows.any { it.caps.tools == dev.locus.core.llm.Support.NO } }
        if (!other) chatOnlyNote(state.controls, anyChatOnly)?.let { SectionNote(it.asString(), Modifier.padding(bottom = Spacing.sm)) }
        val firstProvider = sections.indexOfFirst { it.provider != null }
        sections.forEachIndexed { index, section ->
            val provider = section.provider
            if (provider == null) {
                SectionLabel(
                    when (section.key) {
                        FAVORITES_KEY -> stringResource(R.string.chat_modelsheet_favourites)
                        RECENT_KEY -> stringResource(R.string.chat_modelsheet_recent)
                        OTHERS_KEY -> stringResource(R.string.chat_modelsheet_others)
                        else -> section.title
                    },
                )
                LocusCard(contentPadding = PaddingValues(0.dp)) {
                    section.rows.forEachIndexed { i, row ->
                        if (i > 0) GroupDivider(inset = Spacing.lg)
                        PickerModelRow(
                            row, showProvider = true, onPick = { pick(row) }, onToggleFavorite = { onToggleFavorite(row.ref) }, inUseRes = inUseLabel(compare, planRun),
                            onAdd = { onChangeModels(row.ref.providerId, PickerChange.Add(row.id)) },
                        )
                    }
                }
                // Under the rows, as the sheet's other notes: what these are, then how many more matched.
                if (section.key == OTHERS_KEY) SectionNote(stringResource(R.string.chat_modelsheet_others_note), Modifier.padding(top = Spacing.sm))
                if (section.more > 0) SectionNote(pluralStringResource(R.plurals.chat_modelsheet_more, section.more, section.more), Modifier.padding(top = Spacing.sm))
            } else {
                val open = searching || provider.id in expanded
                // Under favourites and recents, a label marks where the providers' own lists begin.
                if (index == firstProvider && index > 0) SectionLabel(stringResource(R.string.chat_modelsheet_all))
                ProviderCard(
                    section = section,
                    provider = provider,
                    isCurrent = provider.id == current?.id,
                    open = open,
                    canCollapse = !searching,
                    onToggle = { expanded = if (provider.id in expanded) expanded - provider.id else expanded + provider.id },
                    onPick = pick,
                    onToggleFavorite = onToggleFavorite,
                    inUse = inUseLabel(compare, planRun),
                    searching = searching,
                    onBrowse = { browsing = provider.id },
                    onRetry = { onRetryModels(provider.id) },
                )
            }
        }
        if (searching && sections.none { it.rows.isNotEmpty() }) SectionNote(stringResource(R.string.chat_modelsheet_no_match, query.trim()), Modifier.padding(top = Spacing.md))
        if (!picker.catalogOn) CatalogOffer(onEnableCatalog)
        // Settings links (the app routes them): every provider's "Models in the picker", and on-device models, in one card.
        dev.locus.core.designsystem.Locus.settings?.let { links ->
            LocusCard(Modifier.padding(top = Spacing.md), contentPadding = PaddingValues(0.dp)) {
                dev.locus.core.designsystem.AddRow(stringResource(R.string.chat_modelsheet_manage), icon = LocusIcons.Settings) {
                    onDismiss()
                    links.open(dev.locus.core.model.SettingsDestination.Models)
                }
                if (!other) {
                    GroupDivider(inset = Spacing.lg)
                    dev.locus.core.designsystem.AddRow(stringResource(R.string.chat_modelsheet_get_on_device), icon = LocusIcons.Phone) {
                        onDismiss()
                        links.open(dev.locus.core.model.SettingsDestination.OnDeviceModels)
                    }
                }
            }
        }
        SectionNote(
            stringResource(
                when {
                    compare -> R.string.chat_compare_cache_note
                    planRun -> R.string.chat_plan_run_cache_note
                    else -> R.string.chat_modelsheet_cache_note
                },
            ),
            Modifier.padding(top = Spacing.md),
        )
    }
    val browsed = state.providers.firstOrNull { it.id == browsing }
    if (browsed != null) {
        dev.locus.core.ui.ModelBrowserSheet(
            provider = dev.locus.core.ui.BrowserProvider(browsed.id, browsed.name, browsed.baseUrl, browsed.format, browsed.model, browsed.contextWindow),
            list = picker.lists[browsed.id],
            choice = picker.yours[browsed.id] ?: dev.locus.core.model.PickerChoice.ALL,
            catalog = picker.catalog,
            onChange = { onChangeModels(browsed.id, it) },
            onRetry = { onRetryModels(browsed.id) },
            onDismiss = { browsing = null },
        )
    }
}

/** What the marked row's chip says: the chat's model, the second model (Compare), or the plan's ("Runs the plan"). */
@androidx.annotation.StringRes
private fun inUseLabel(compare: Boolean, planRun: Boolean): Int = when {
    compare -> R.string.chat_compare_second_chip
    planRun -> R.string.chat_plan_run_chip
    else -> R.string.chat_modelsheet_in_use
}

@Composable
private fun ProviderCard(
    section: PickerSection,
    provider: ChatProvider,
    isCurrent: Boolean,
    open: Boolean,
    canCollapse: Boolean,
    onToggle: () -> Unit,
    onPick: (PickerRow) -> Unit,
    onToggleFavorite: (ModelRef) -> Unit,
    @androidx.annotation.StringRes inUse: Int = R.string.chat_modelsheet_in_use,
    searching: Boolean = false,
    /** Opens the provider's whole list to choose "your models". */
    onBrowse: () -> Unit = {},
    onRetry: () -> Unit = {},
) {
    val hideShowLabel = stringResource(if (open) R.string.chat_modelsheet_hide else R.string.chat_modelsheet_show)
    val expandedLabel = stringResource(if (open) R.string.chat_modelsheet_expanded else R.string.chat_modelsheet_collapsed)
    LocusCard(Modifier.padding(bottom = Spacing.sm), contentPadding = PaddingValues(0.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .then(
                    if (canCollapse) {
                        Modifier
                            .clickable(onClickLabel = hideShowLabel, onClick = onToggle)
                            .semantics { stateDescription = expandedLabel }
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProviderBadge(provider.name, provider.baseUrl, provider.onDevice, size = IconSize.tileSmall, model = provider.model)
            Column(Modifier.weight(1f).padding(start = Spacing.md)) {
                Text(providerName(provider.name), style = LocusType.rowTitle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                // Up to three lines: the default and the model count ("8 of 300 models") are both worth reading, at 200% too.
                SupportingText(providerStatus(LocalResources.current, section.list, provider.model, section.takeIf { it.choosing }?.let { it.shown to it.total }), maxLines = 3)
            }
            if (isCurrent) StatusDot(Tone.Brand)
            // The row says Show or Hide models to TalkBack (onClickLabel); the chevron shows which way it goes.
            if (canCollapse) Icon(LocusIcons.ChevronRight, contentDescription = null, modifier = Modifier.padding(start = Spacing.sm).rotate(if (open) -90f else 90f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) {
            section.rows.forEach { row ->
                GroupDivider(inset = 0.dp)
                PickerModelRow(row, showProvider = false, onPick = { onPick(row) }, onToggleFavorite = { onToggleFavorite(row.ref) }, inUseRes = inUse)
            }
            ProviderCardFooter(section, provider, searching, onBrowse, onRetry)
        }
    }
}

/**
 * Under an open provider card's models: the "only the default" hint, the list's state (loading, failed with
 * Try again, how many more), and the way into the provider's whole list ("Add models").
 */
@Composable
private fun ProviderCardFooter(section: PickerSection, provider: ChatProvider, searching: Boolean, onBrowse: () -> Unit, onRetry: () -> Unit) {
    // Inside the card: the notes take the rows' inset rather than the card's edge.
    val note = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
    Column(Modifier.fillMaxWidth()) {
        if (section.onlyDefault && !searching) SectionNote(stringResource(R.string.chat_modelsheet_only_default), note)
        when (val list = section.list) {
            is ModelList.Failed -> {
                SectionNote(
                    stringResource(if (section.choosing) R.string.chat_modelsheet_load_failed_yours else R.string.chat_modelsheet_load_failed, list.message),
                    Modifier.padding(start = Spacing.lg, end = Spacing.lg, top = Spacing.sm),
                )
                TextButton(onClick = onRetry, modifier = Modifier.padding(start = Spacing.sm)) {
                    Text(stringResource(dev.locus.core.designsystem.R.string.common_try_again))
                }
            }
            null, ModelList.Loading -> SectionNote(stringResource(R.string.chat_modelsheet_loading), note)
            is ModelList.Loaded -> if (section.more > 0) SectionNote(pluralStringResource(R.plurals.chat_modelsheet_more, section.more, section.more), note)
        }
        // The whole list, to choose what's listed: for any provider already choosing, and for a hosted one whose list
        // has loaded with more than its default (nothing to choose otherwise).
        val canChoose = !provider.onDevice && ((section.list as? ModelList.Loaded)?.models?.size ?: 0) > 1
        if (!searching && (section.choosing || canChoose)) {
            GroupDivider(inset = 0.dp)
            dev.locus.core.designsystem.AddRow(stringResource(if (section.choosing) R.string.chat_modelsheet_add_models else R.string.chat_modelsheet_choose_models), onClick = onBrowse)
        }
    }
}

/**
 * What the sheet says about tools and Chat only models: before the first message, that picking one
 * starts the chat without tools; once a chat-only chat has started, that it stays that way.
 */
internal fun chatOnlyNote(controls: ChatControls, anyChatOnly: Boolean): UiText? = when {
    controls.chatOnly && !controls.empty -> UiText.Res(R.string.chat_modelsheet_chat_only_started)
    controls.empty && anyChatOnly -> UiText.Res(R.string.chat_modelsheet_chat_only_new)
    else -> null
}

/**
 * The provider card's line: "Default: Claude Opus 5.5 · 3 models", or with "your models" ([chosen]: how many
 * of how many the sheet lists) "Default: … · 12 of 534 models". The listed name where there is one (an
 * on-device default is a "gguf:…" key, not a name); the model count only once the list has loaded.
 */
internal fun providerStatus(resources: Resources, list: ModelList?, default: String, chosen: Pair<Int, Int>? = null): String {
    val shown = (list as? ModelList.Loaded)?.models?.firstOrNull { it.id == default }?.takeIf { it.detail != null }?.displayName ?: default
    val base = resources.getString(R.string.chat_modelsheet_default_is, shown.ifBlank { resources.getString(R.string.chat_modelsheet_not_set) })
    return when {
        list !is ModelList.Loaded -> base
        chosen != null -> resources.getQuantityString(R.plurals.chat_modelsheet_status_chosen, chosen.second, base, chosen.first, chosen.second)
        else -> resources.getQuantityString(R.plurals.chat_modelsheet_status_models, list.models.size, base, list.models.size)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerModelRow(
    row: PickerRow,
    showProvider: Boolean,
    onPick: () -> Unit,
    onToggleFavorite: () -> Unit,
    @androidx.annotation.StringRes inUseRes: Int = R.string.chat_modelsheet_in_use,
    /** A row from outside "your models" ([PickerRow.outside]): its trailing button adds it instead of starring it. */
    onAdd: () -> Unit = {},
) {
    val resources = LocalResources.current
    // Picking the second model (Compare) or the plan's: the marked row is that one, and the chat's own model says so.
    val inUse = stringResource(inUseRes)
    val subtitle = listOfNotNull(
        row.detail ?: row.id.takeIf { it != row.title },
        resources.providerName(row.providerName).takeIf { showProvider },
        stringResource(R.string.chat_modelsheet_default).takeIf { row.isDefault },
        stringResource(R.string.chat_modelsheet_in_use_unlisted).takeIf { row.inUseOnly },
        stringResource(R.string.chat_modelsheet_unlisted).takeIf { row.unlisted },
        // Unknown never disqualifies a model, but the sheet says what couldn't be checked for this chat.
        unconfirmedLabel(resources, row.fit),
    ).joinToString(" · ").ifEmpty { null }
    // The chat's model says so in its chips, not with a check in the trailing column, so the name
    // and detail keep the row's width beside the star (at 200% font too).
    val chips = listOfNotNull((inUse to Tone.Brand).takeIf { row.selected }, (stringResource(R.string.chat_compare_chat_chip) to Tone.Neutral).takeIf { row.chatModel }) +
        capabilityChips(resources, row.caps).map { it to Tone.Neutral } +
        listOfNotNull(chatOnlyChip(row.caps, row.fit)?.let { it to Tone.Caution }, cantUseLabel(resources, row.fit)?.let { it to Tone.Caution })
    ListRow(
        title = row.title,
        subtitle = subtitle,
        // The name and detail ("Q4_K_M · 0.5 GB · llama.cpp") wrap rather than hide behind the star.
        titleMaxLines = 2,
        subtitleMaxLines = 3,
        onClick = onPick,
        enabled = row.pickable,
        modifier = Modifier.semantics {
            selected = row.selected
            if (row.selected) stateDescription = inUse
        },
        leading = { ModelLogo(row.id, size = IconSize.tileSmall) },
        meta = if (chips.isEmpty()) {
            null
        } else {
            {
                dev.locus.core.designsystem.ChipFlow {
                    chips.forEach { (label, tone) -> LocusChip(label, tone = tone) }
                }
            }
        },
        trailing = {
            if (row.outside) {
                IconButton(onClick = onAdd) {
                    Icon(
                        LocusIcons.Add,
                        contentDescription = stringResource(R.string.chat_modelsheet_add_to_yours, row.title),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(IconSize.medium),
                    )
                }
            } else {
                IconButton(onClick = onToggleFavorite) {
                    Icon(
                        if (row.favorite) LocusIcons.StarFilled else LocusIcons.Star,
                        contentDescription = stringResource(if (row.favorite) R.string.chat_modelsheet_unfavourite else R.string.chat_modelsheet_favourite, row.title),
                        tint = if (row.favorite) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(IconSize.medium),
                    )
                }
            }
        },
    )
}

/** Asks once per sheet whether to fill in model details from models.dev; off until the user says yes. */
@Composable
private fun CatalogOffer(onEnable: () -> Unit) {
    LocusCard(Modifier.padding(top = Spacing.md)) {
        Text(stringResource(R.string.chat_modelsheet_catalog_title), style = LocusType.rowTitle)
        SupportingText(
            stringResource(R.string.chat_modelsheet_catalog_body),
            Modifier.padding(top = Spacing.xs),
        )
        dev.locus.core.designsystem.ActionRow(contentPadding = PaddingValues(0.dp)) {
            dev.locus.core.designsystem.SettingsLink(dev.locus.core.model.SettingsDestination.Models)
            TextButton(onClick = onEnable) { Text(stringResource(R.string.chat_modelsheet_turn_on)) }
        }
    }
}

@androidx.compose.ui.tooling.preview.Preview(name = "On-device", widthDp = 360, heightDp = 900)
@Composable
private fun ModelSheetOnDevicePreview() {
    val phone = chatProvider(dev.locus.core.model.ProviderConfig("p", "On this phone", dev.locus.core.model.ApiFormat.ON_DEVICE, "", "gguf:qwen3.5-0.8b-q4_k_m", requiresKey = false))
    val anthropic = chatProvider(dev.locus.core.model.ProviderConfig("a", "Anthropic", dev.locus.core.model.ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"))
    val lists = mapOf(
        "p" to dev.locus.core.data.repository.ModelList.Loaded(
            listOf(
                dev.locus.core.llm.RemoteModel("gguf:qwen3.5-0.8b-q4_k_m", "Qwen3.5 0.8B", contextWindow = 16_384, tools = false, detail = "Q4_K_M · 0.5 GB · llama.cpp"),
                dev.locus.core.llm.RemoteModel("gguf:qwen3.5-2b-q4_k_m", "Qwen3.5 2B", contextWindow = 16_384, tools = true, detail = "Q4_K_M · 1.3 GB · llama.cpp"),
                dev.locus.core.llm.RemoteModel("gguf:gemma-3-1b-it-q8_0", "Gemma 3 1B", contextWindow = 16_384, tools = false, detail = "Q8_0 · 1.1 GB · llama.cpp"),
            ),
        ),
        "a" to dev.locus.core.data.repository.ModelList.Loaded(listOf(dev.locus.core.llm.RemoteModel("claude-opus-5-5", "Claude Opus 5.5"))),
    )
    dev.locus.core.designsystem.LocusTheme {
        ModelSheet(
            ComposerSettings(provider = phone, providers = listOf(phone, anthropic), controls = ChatControls(model = "gguf:qwen3.5-0.8b-q4_k_m", chatOnly = true), picker = ModelPickerData(lists = lists)),
            onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onEnableCatalog = {}, onDismiss = {},
        )
    }
}
