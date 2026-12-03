package dev.locus.feature.chat

import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.CatalogModel
import dev.locus.core.llm.Fit
import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.ModelCapabilityResolver
import dev.locus.core.llm.ModelRequirements
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PickerChoice
import dev.locus.core.model.PickerModels

/**
 * An on-device model's name from [provider]'s list ("Qwen3.5 0.8B" for `gguf:qwen3.5-0.8b-q4_k_m`), the
 * title the model sheet gives its row; null for a hosted provider, or while the list doesn't have the
 * model. Hosted models keep their short id in the composer ([dev.locus.core.model.ModelNames.short]): their list names can be
 * long, and the id is what their provider's docs use.
 */
internal fun onDeviceModelName(provider: ChatProvider?, model: String, lists: Map<String, ModelList>): String? {
    if (provider?.onDevice != true || model.isBlank()) return null
    return (lists[provider.id] as? ModelList.Loaded)?.models?.firstOrNull { it.id == model }
        ?.displayName?.trim()?.takeIf { it.isNotEmpty() && it != model }
}

/**
 * One model row under a provider in the model sheet. [inUseOnly] marks the chat's model when the
 * provider's list doesn't have it (not loaded yet, failed, or the provider stopped listing it).
 */
internal data class PickRow(val providerId: String, val id: String, val isDefault: Boolean, val selected: Boolean, val inUseOnly: Boolean = false)

/**
 * The rows the sheet shows for [p]: its default, the chat's model if the list lacks it, then the
 * rest of [listed]. Exactly the row whose id is the chat's model ([ChatControls.model], resolved by
 * [dev.locus.core.model.effectiveModel] like the runner's) is selected, so the tick always marks
 * what the requests use, whether or not the model is overridden.
 */
internal fun providerRows(p: ChatProvider, listed: List<String>?, currentProviderId: String?, controls: ChatControls): List<PickRow> {
    val inUse = controls.model.takeIf { p.id == currentProviderId && it.isNotBlank() }
    val default = PickRow(p.id, p.model, isDefault = true, selected = inUse == p.model)
    val others = listed.orEmpty().filter { it != p.model }.distinct()
    val missing = inUse?.takeIf { it != p.model && it !in others }?.let { PickRow(p.id, it, isDefault = false, selected = true, inUseOnly = true) }
    return listOf(default) + listOfNotNull(missing) + others.map { PickRow(p.id, it, isDefault = false, selected = it == inUse) }
}

/**
 * A row as the sheet draws it. [title] is the display name where one is known, else the id. [caps] is
 * what's known of the model ([capabilitiesOf]); [fit] how it serves the chat the sheet is for (always
 * [Fit.OK] when the sheet isn't for a chat).
 */
internal data class PickerRow(
    val ref: ModelRef,
    val title: String,
    val providerName: String,
    val isDefault: Boolean,
    val selected: Boolean,
    val favorite: Boolean,
    val inUseOnly: Boolean = false,
    val caps: ModelCapabilities = ModelCapabilities.UNKNOWN,
    val fit: Fit = Fit.OK,
    /** Shown instead of the id when the id means nothing to a person (an on-device file's "gguf:…" key). */
    val detail: String? = null,
    /** Compare models: whether the row can be picked as the second model (see [forCompare]). */
    val pickable: Boolean = true,
    /** Compare models: this is the chat's own model (it answers anyway, so it isn't offered as the second). */
    val chatModel: Boolean = false,
    /** A search match from outside the provider's "your models" ([OTHERS_KEY]): it can be picked, and offers Add. */
    val outside: Boolean = false,
    /** One of "your models" that the provider's loaded list doesn't have (it may have been retired). */
    val unlisted: Boolean = false,
) {
    val id: String get() = ref.model
    val key: String get() = "${ref.providerId}\u0000${ref.model}"
}

/**
 * A block of the sheet: favourites, recents, other models (search only), or one provider ([provider] set, with
 * its list's state in [list] and how many matches [more] were left out). [choosing]: the provider lists only
 * "your models" ([shown] of its [total] listed models); false while it lists every model.
 */
internal data class PickerSection(
    val key: String,
    val title: String,
    val rows: List<PickerRow>,
    val provider: ChatProvider? = null,
    val list: ModelList? = null,
    val more: Int = 0,
    val choosing: Boolean = false,
    val shown: Int = 0,
    val total: Int = 0,
    /** Choosing, with nothing chosen beyond the default: the sheet suggests adding some. */
    val onlyDefault: Boolean = false,
)

internal const val FAVORITES_KEY = "favorites"
internal const val RECENT_KEY = "recent"

/** Search matches from outside every provider's "your models" (docs/design/model-picker.md). */
internal const val OTHERS_KEY = "others"

/**
 * The model sheet's contents.
 *
 * Without a [query]: favourites (in the order starred), then recent picks not already starred,
 * then each provider's models (default first, as [providerRows] orders them). A provider with a
 * choice in [yours] that isn't "all" lists only its chosen models ("your models",
 * docs/design/model-picker.md), in its list's order, besides its default and the chat's own model.
 *
 * With a query, every provider is searched at once (id, display name and provider name; every
 * word must match): matching favourites first, then each provider's matches among the models it
 * lists, its recent picks first, then names that start with the query; then matches from outside
 * "your models", every provider's together ([OTHERS_KEY]), so nothing the providers list is out of
 * reach. Providers still loading or failed stay listed so it's clear their models weren't searched.
 */
internal fun buildModelPicker(
    providers: List<ChatProvider>,
    lists: Map<String, ModelList>,
    currentProviderId: String?,
    controls: ChatControls,
    favorites: List<ModelRef>,
    recents: List<ModelRef>,
    query: String = "",
    catalog: (ChatProvider, String) -> CatalogModel? = { _, _ -> null },
    perProvider: Int = MAX_MODELS_PER_PROVIDER,
    /** What the chat needs ([chatNeeds]); models that can't serve it are marked, never hidden. Null: no chat. */
    needs: ModelRequirements? = null,
    /** Each provider's "your models" ([dev.locus.core.model.PickerModels.view]); a provider not here lists every model. */
    yours: Map<String, PickerChoice> = emptyMap(),
    /** A model the sheet must list even when it isn't one of "your models": Compare's second model, the plan's run model. */
    keep: ModelRef? = null,
): List<PickerSection> {
    val byId = providers.associateBy { it.id }
    val remote: Map<String, Map<String, RemoteModel>> = lists.mapValues { (_, l) -> (l as? ModelList.Loaded)?.models?.associateBy { it.id }.orEmpty() }
    val favoriteSet = favorites.toSet()

    fun row(p: ChatProvider, id: String, isDefault: Boolean, inUseOnly: Boolean = false, unlisted: Boolean = false): PickerRow {
        val listed = remote[p.id]?.get(id)
        val known = catalog(p, id)
        val name = listed?.displayName?.takeIf { it.isNotBlank() && it != id } ?: known?.name
        val ref = ModelRef(p.id, id)
        val caps = ModelCapabilityResolver.resolve(p.format, p.baseUrl, id, listed, known, p.contextWindow?.takeIf { id == p.model })
        return PickerRow(
            ref = ref,
            title = name ?: id,
            providerName = p.name,
            isDefault = isDefault,
            selected = p.id == currentProviderId && id == controls.model,
            favorite = ref in favoriteSet,
            inUseOnly = inUseOnly,
            caps = caps,
            fit = needs?.let(caps::fit) ?: Fit.OK,
            detail = listed?.detail,
            unlisted = unlisted,
        )
    }

    fun refRow(ref: ModelRef): PickerRow? = byId[ref.providerId]?.let { p -> row(p, ref.model, isDefault = ref.model == p.model) }

    fun listedIds(p: ChatProvider): List<String>? = (lists[p.id] as? ModelList.Loaded)?.ids

    /** [p]'s choice when it lists only "your models"; null while it lists every model. */
    fun choosing(p: ChatProvider): PickerChoice? = yours[p.id]?.takeUnless { it.all }

    fun providerSection(p: ChatProvider, rows: List<PickerRow>): PickerSection {
        val shown = rows.take(perProvider).let { top -> top + rows.drop(perProvider).filter { it.selected } }
        val choice = choosing(p)
        val listed = listedIds(p).orEmpty()
        return PickerSection(
            p.id, p.name, shown, provider = p, list = lists[p.id], more = rows.size - shown.size,
            choosing = choice != null,
            shown = choice?.let { PickerModels.shownCount(it, listed, p.model) } ?: listed.distinct().size,
            total = listed.distinct().size,
            onlyDefault = choice != null && choice.chosen.none { it.isNotBlank() && it != p.model },
        )
    }

    fun allRows(p: ChatProvider): List<PickerRow> =
        providerRows(p, listedIds(p), currentProviderId, controls)
            .filter { it.id.isNotBlank() }
            .map { row(p, it.id, it.isDefault, it.inUseOnly) }

    /**
     * The rows [p] lists: every model, or with a choice its default, the chat's model and the chosen ones (in the
     * list's order; chosen ids the loaded list lacks go last, marked). The chat's model is never left out.
     */
    fun yourRows(p: ChatProvider): List<PickerRow> {
        val choice = choosing(p) ?: return allRows(p)
        val listed = listedIds(p)
        val order = listed?.withIndex()?.associate { (i, id) -> id to i }.orEmpty()
        val kept = keep?.takeIf { it.providerId == p.id }?.model
        val chosen = (choice.chosen + listOfNotNull(kept)).map { it.trim() }.filter { it.isNotEmpty() }.distinct().sortedBy { order[it] ?: Int.MAX_VALUE }
        return providerRows(p, chosen, currentProviderId, controls)
            .filter { it.id.isNotBlank() }
            .map { r ->
                // The chat's model may be in the provider's list without being one of "your models": that's no warning.
                val inUseOnly = r.inUseOnly && (listed == null || r.id !in listed)
                row(p, r.id, r.isDefault, inUseOnly, unlisted = listed != null && !r.inUseOnly && !r.isDefault && r.id !in listed)
            }
    }

    val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty()) {
        val favoriteRows = favorites.mapNotNull(::refRow)
        val recentRows = recents.filterNot { it in favoriteSet }.mapNotNull(::refRow)
        return listOfNotNull(
            PickerSection(FAVORITES_KEY, "Favourites", favoriteRows).takeIf { favoriteRows.isNotEmpty() },
            PickerSection(RECENT_KEY, "Recent", recentRows).takeIf { recentRows.isNotEmpty() },
        ) + providers.map { p -> providerSection(p, yourRows(p)) }
    }

    fun PickerRow.matches(): Boolean {
        val haystack = "$title $id $providerName".lowercase()
        return terms.all { it in haystack }
    }
    val whole = terms.joinToString(" ")
    val recentRank = recents.withIndex().associate { (i, r) -> r to i }
    val favoriteRows = favorites.mapNotNull(::refRow).filter { it.matches() }
    val ranking = compareBy<PickerRow>(
        { recentRank[it.ref] ?: Int.MAX_VALUE },
        { if (it.title.lowercase().startsWith(whole) || it.id.lowercase().startsWith(whole)) 0 else 1 },
    )
    val sections = providers.mapNotNull { p ->
        val matches = yourRows(p).filter { it.matches() && !it.favorite }.sortedWith(ranking)
        val list = lists[p.id]
        if (matches.isEmpty() && list is ModelList.Loaded) null else providerSection(p, matches)
    }
    // Every provider's matches it doesn't list: nothing is lost by choosing, it's just not shown until searched.
    val others = providers.flatMap { p ->
        if (choosing(p) == null) return@flatMap emptyList()
        val listedHere = yourRows(p).mapTo(HashSet()) { it.id }
        allRows(p).filter { it.id !in listedHere && it.matches() && !it.favorite }.sortedWith(ranking).map { it.copy(outside = true) }
    }
    val othersShown = others.take(perProvider)
    return listOfNotNull(PickerSection(FAVORITES_KEY, "Favourites", favoriteRows).takeIf { favoriteRows.isNotEmpty() }) + sections +
        listOfNotNull(PickerSection(OTHERS_KEY, "Other models", othersShown, more = others.size - othersShown.size).takeIf { othersShown.isNotEmpty() })
}

internal const val MAX_MODELS_PER_PROVIDER = 40

/** "200K", "1M": a context window in the sheet's capability chips. */
internal fun contextLabel(tokens: Int): String = Fit.tokensLabel(tokens)
