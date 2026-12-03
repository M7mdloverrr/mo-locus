package dev.locus.core.model

import kotlinx.serialization.Serializable

/**
 * Which of a provider's models the model sheet lists ([AppSettings.pickerModels]; docs/design/model-picker.md).
 * With [all] every model the provider lists; otherwise only [chosen] ("your models"), in the order added. The
 * provider's default is listed either way. [chosen] is kept while [all] is on, so switching back restores it.
 */
@Serializable
data class PickerChoice(
    val all: Boolean = false,
    val chosen: List<String> = emptyList(),
) {
    companion object {
        /** Every listed model: what the sheet did before "your models", and still does for short lists. */
        val ALL = PickerChoice(all = true)
    }
}

/** A change to a provider's [PickerChoice], made in the model browser or from a search result. */
sealed interface PickerChange {
    /** Lists [model] in the sheet (a no-op while every model is listed). */
    data class Add(val model: String) : PickerChange

    /** Stops listing [model]; while every model is listed, this switches to choosing all the others. */
    data class Remove(val model: String) : PickerChange

    /** [on]: list every model. Off: list the chosen ones, starting from the models already in use if none are. */
    data class ShowAll(val on: Boolean) : PickerChange
}

/**
 * "Your models": the rules for which models the model sheet lists per provider (docs/design/model-picker.md).
 *
 * A provider with no stored choice lists every model while its list is [SMALL_LIST] or shorter (nothing changes
 * for it), and otherwise the models already in use ([referenced]). The first time a longer list loads, that
 * seed is stored ([seed]), so it stays put as recents come and go.
 */
object PickerModels {
    /** Lists this long or shorter are shown whole until the user chooses. */
    const val SMALL_LIST = 20

    /**
     * The models of [provider] that something refers to, its default first: favourites, recent picks, backup
     * models, the helper model, Compare's turns and tallies, and [extra] (chats' and projects' models, read
     * from the database by the caller). Blank ids (meaning "the provider's default") are dropped.
     */
    fun referenced(settings: AppSettings, provider: ProviderConfig, extra: Collection<String> = emptyList()): List<String> {
        val refs = settings.favoriteModels + settings.recentModels + settings.fallbackModels +
            settings.compareTurns.flatMap { listOfNotNull(it.chat, it.other, it.kept) } +
            settings.modelPicks.flatMap { listOf(it.first, it.second) }
        val helper = settings.helperModel.takeIf { settings.helperProviderId == provider.id }
        return (listOf(provider.model) + refs.filter { it.providerId == provider.id }.map { it.model } + listOfNotNull(helper) + extra)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * What the sheet lists for [provider] whose list holds [listed] (null while it hasn't loaded): the stored
     * choice, else every model for a short or unknown list, else the [referenced] seed.
     */
    fun view(settings: AppSettings, provider: ProviderConfig, listed: List<String>?): PickerChoice =
        settings.pickerModels[provider.id] ?: when {
            listed == null || listed.size <= SMALL_LIST -> PickerChoice.ALL
            else -> PickerChoice(chosen = referenced(settings, provider))
        }

    /**
     * [settings] with [provider]'s seed stored, the first time its list ([listed]) is longer than [SMALL_LIST]; the
     * same settings when a choice is stored already or the list is short.
     */
    fun seed(settings: AppSettings, provider: ProviderConfig, listed: List<String>, extra: Collection<String> = emptyList()): AppSettings {
        val skip = provider.id in settings.pickerModels || listed.size <= SMALL_LIST || settings.providers.none { it.id == provider.id }
        return if (skip) settings else settings.copy(pickerModels = settings.pickerModels + (provider.id to PickerChoice(chosen = referenced(settings, provider, extra))))
    }

    /** [settings] with [change] made to [providerId]'s choice, starting from what the sheet shows now ([view]). */
    fun apply(settings: AppSettings, providerId: String, listed: List<String>?, change: PickerChange): AppSettings {
        val provider = settings.providers.firstOrNull { it.id == providerId } ?: return settings
        val current = view(settings, provider, listed)
        val next = next(settings, provider, listed, current, change)
        // Nothing changed: an automatic choice stays automatic (a short list that grows is still seeded then).
        return if (next == current) settings else settings.copy(pickerModels = settings.pickerModels + (providerId to next))
    }

    private fun next(settings: AppSettings, provider: ProviderConfig, listed: List<String>?, current: PickerChoice, change: PickerChange): PickerChoice =
        when (change) {
            is PickerChange.Add -> {
                val model = change.model.trim()
                if (model.isEmpty() || current.all || model in current.chosen) current else current.copy(chosen = current.chosen + model)
            }
            is PickerChange.Remove -> {
                val model = change.model.trim()
                if (current.all) {
                    // Unticking one model of the full list keeps the others.
                    PickerChoice(chosen = (listed ?: referenced(settings, provider)).map { it.trim() }.filter { it.isNotEmpty() && it != model }.distinct())
                } else {
                    current.copy(chosen = current.chosen - model)
                }
            }
            is PickerChange.ShowAll -> if (change.on) {
                current.copy(all = true)
            } else {
                current.copy(all = false, chosen = current.chosen.ifEmpty { referenced(settings, provider) })
            }
        }

    /** How many of [listed] the sheet shows under [choice] ("12 of 534"); the default always counts. */
    fun shownCount(choice: PickerChoice, listed: List<String>, default: String): Int =
        if (choice.all) listed.distinct().size else listed.distinct().count { it in choice.chosen || it == default }
}
