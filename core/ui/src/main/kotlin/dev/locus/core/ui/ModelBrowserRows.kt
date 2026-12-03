package dev.locus.core.ui

import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.RemoteModel
import dev.locus.core.llm.Support
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.PickerChoice

/* The model browser's rows, search and filters, kept apart from the sheet so they're tested without a screen. */

/**
 * The provider whose models the browser shows: what it needs to name the provider and to tell what each
 * model can do ([ModelCapabilityResolver]). [default] is its default model, always listed in the sheet.
 */
data class BrowserProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val format: ApiFormat,
    val default: String,
    val contextWindow: Int? = null,
)

/** The model browser's quick filters, each offered only when some model of the list qualifies. */
enum class BrowserFilter { YOURS, TOOLS, VISION, LONG_CONTEXT, FREE }

/**
 * One model in the browser: [chosen] means the model sheet lists it ([isDefault] always is); [listed] is false
 * for a chosen model the provider's list doesn't (or can't yet) show.
 */
data class BrowserRow(
    val id: String,
    val title: String,
    val detail: String? = null,
    val caps: ModelCapabilities = ModelCapabilities.UNKNOWN,
    val free: Boolean = false,
    val chosen: Boolean,
    val isDefault: Boolean = false,
    val listed: Boolean = true,
)

/** A context window this large or larger passes the "Long context" filter. */
const val LONG_CONTEXT_TOKENS = 128_000

/**
 * The browser's rows: the provider's [models] in its order (null while the list isn't loaded), then the default
 * and the chosen models the list doesn't show, so a model can be removed while offline. [describe] says what
 * a model can do and whether it's free.
 */
fun browserRows(
    models: List<RemoteModel>?,
    choice: PickerChoice,
    default: String,
    describe: (id: String, listed: RemoteModel?) -> Pair<ModelCapabilities, Boolean> = { _, _ -> ModelCapabilities.UNKNOWN to false },
): List<BrowserRow> {
    fun row(id: String, listed: RemoteModel?): BrowserRow {
        val (caps, free) = describe(id, listed)
        return BrowserRow(
            id = id,
            title = listed?.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: id,
            detail = listed?.detail,
            caps = caps,
            free = free,
            chosen = choice.all || id in choice.chosen || id == default,
            isDefault = id == default,
            // Before the list loads (or when it can't) nothing is known to be missing from it.
            listed = listed != null || models == null,
        )
    }
    val listed = models.orEmpty().distinctBy { it.id }.filter { it.id.isNotBlank() }
    val ids = listed.mapTo(HashSet()) { it.id }
    // While every model is listed there's nothing chosen beyond the list to show.
    val extra = (listOf(default) + if (choice.all) emptyList() else choice.chosen).filter { it.isNotBlank() && it !in ids }.distinct()
    return extra.map { row(it, null) } + listed.map { row(it.id, it) }
}

/** Whether [id] is free to use: OpenRouter's ":free" variants, or a catalogue price of nothing in and out. */
fun isFreeModel(id: String, price: dev.locus.core.model.ModelPrice?): Boolean =
    id.endsWith(":free") || (price != null && price.input == 0.0 && price.output == 0.0)

/** [rows] that match every word of [query] (name or id) and every filter in [filters]. */
fun filterBrowserRows(rows: List<BrowserRow>, query: String, filters: Set<BrowserFilter>): List<BrowserRow> {
    val terms = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return rows.filter { r ->
        val haystack = "${r.title} ${r.id}".lowercase()
        terms.all { it in haystack } && filters.all { r.passes(it) }
    }
}

private fun BrowserRow.passes(filter: BrowserFilter): Boolean = when (filter) {
    BrowserFilter.YOURS -> chosen
    BrowserFilter.TOOLS -> caps.tools == Support.YES
    BrowserFilter.VISION -> caps.vision == Support.YES
    BrowserFilter.LONG_CONTEXT -> (caps.contextWindow ?: 0) >= LONG_CONTEXT_TOKENS
    BrowserFilter.FREE -> free
}

/**
 * The filters worth offering for [rows]: "Your models" while choosing, and each ability filter only when at
 * least one model is known to have it (a list with no known facts offers none, rather than empty results).
 */
fun browserFilters(rows: List<BrowserRow>, choice: PickerChoice): List<BrowserFilter> =
    BrowserFilter.entries.filter { f -> if (f == BrowserFilter.YOURS) !choice.all else rows.any { it.passes(f) } }
