package dev.locus.core.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** "Your models" (docs/design/model-picker.md): the threshold, the seed, and the changes the browser makes. */
class PickerModelsTest {
    private val router = ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "openai/gpt-5")
    private val anthropic = ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5")
    private val long = (1..534).map { "vendor/model-$it" }
    private val short = (1..PickerModels.SMALL_LIST).map { "model-$it" }

    private val settings = AppSettings(
        providers = listOf(router, anthropic),
        favoriteModels = listOf(ModelRef("r", "google/gemini-3-pro"), ModelRef("a", "claude-haiku-5")),
        recentModels = listOf(ModelRef("r", "deepseek/v4"), ModelRef("r", "google/gemini-3-pro")),
        fallbackModels = listOf(ModelRef("r", "meta/llama-5"), ModelRef("r", "")),
        helperProviderId = "r",
        helperModel = "openai/gpt-5-mini",
        compareTurns = listOf(CompareTurn("c", "m", chat = ModelRef("r", "openai/gpt-5"), other = ModelRef("r", "x/compared"), kept = ModelRef("r", "x/compared"))),
        modelPicks = listOf(ModelPickTally(ModelRef("r", "x/tallied"), ModelRef("a", "claude-sonnet-5-5"))),
    )

    @Test
    fun `a short list or one not loaded yet lists every model, as the sheet always did`() {
        assertEquals(PickerChoice.ALL, PickerModels.view(settings, router, short))
        assertEquals(PickerChoice.ALL, PickerModels.view(settings, router, null))
        assertEquals(PickerChoice.ALL, PickerModels.view(settings, router, emptyList()))
    }

    @Test
    fun `a long list starts with every model something uses, default first, and nothing of other providers`() {
        val view = PickerModels.view(settings, router, long)
        assertEquals(false, view.all)
        assertEquals(
            listOf("openai/gpt-5", "google/gemini-3-pro", "deepseek/v4", "meta/llama-5", "x/compared", "x/tallied", "openai/gpt-5-mini"),
            view.chosen,
        )
    }

    @Test
    fun `the seed is stored once with the chats' and projects' models, and never replaces a choice`() {
        val seeded = PickerModels.seed(settings, router, long, extra = listOf(" chat/override ", "openai/gpt-5"))
        val stored = seeded.pickerModels.getValue("r")
        assertTrue("chat/override" in stored.chosen)
        assertEquals(stored.chosen.distinct(), stored.chosen)
        // Seeded again (another sheet, a refresh), with other references by now: unchanged.
        val later = seeded.copy(recentModels = listOf(ModelRef("r", "new/one")))
        assertSame(later, PickerModels.seed(later, router, long, extra = listOf("another")))
        // Short lists store nothing, so one that grows past the threshold later is seeded then.
        assertSame(settings, PickerModels.seed(settings, anthropic, short))
        // A provider removed meanwhile isn't brought back as an entry.
        val gone = settings.copy(providers = listOf(anthropic))
        assertSame(gone, PickerModels.seed(gone, router, long))
    }

    @Test
    fun `adding and removing work on the stored choice`() {
        val s = PickerModels.seed(settings, router, long)
        val added = PickerModels.apply(s, "r", long, PickerChange.Add(" vendor/model-7 "))
        assertEquals("vendor/model-7", added.pickerModels.getValue("r").chosen.last())
        assertSame(added, PickerModels.apply(added, "r", long, PickerChange.Add("vendor/model-7")))
        val removed = PickerModels.apply(added, "r", long, PickerChange.Remove("deepseek/v4"))
        assertTrue("deepseek/v4" !in removed.pickerModels.getValue("r").chosen)
        assertEquals(PickerModels.view(s, anthropic, short), PickerModels.view(removed, anthropic, short))
    }

    @Test
    fun `unticking one model of the full list keeps the others, and ticking while all is listed changes nothing`() {
        assertSame(settings, PickerModels.apply(settings, "r", short, PickerChange.Add("model-3")))
        val next = PickerModels.apply(settings, "r", short, PickerChange.Remove("model-3"))
        val choice = next.pickerModels.getValue("r")
        assertEquals(false, choice.all)
        assertEquals(short - "model-3", choice.chosen)
    }

    @Test
    fun `list every model keeps the chosen ones for switching back, and choosing starts from what's in use`() {
        val chosen = PickerModels.apply(PickerModels.seed(settings, router, long), "r", long, PickerChange.Add("vendor/model-1"))
        val all = PickerModels.apply(chosen, "r", long, PickerChange.ShowAll(true))
        assertTrue(all.pickerModels.getValue("r").all)
        val back = PickerModels.apply(all, "r", long, PickerChange.ShowAll(false))
        assertEquals(chosen.pickerModels.getValue("r"), back.pickerModels.getValue("r"))
        // A short list switched to choosing for the first time starts from the models in use, not empty.
        val fresh = PickerModels.apply(settings, "a", short, PickerChange.ShowAll(false)).pickerModels.getValue("a")
        assertEquals(listOf("claude-opus-5-5", "claude-haiku-5", "claude-sonnet-5-5"), fresh.chosen)
    }

    @Test
    fun `an unknown provider is left alone, and the count always includes the default`() {
        assertSame(settings, PickerModels.apply(settings, "gone", long, PickerChange.Add("x")))
        val choice = PickerChoice(chosen = listOf("vendor/model-2", "not/listed"))
        assertEquals(2, PickerModels.shownCount(choice, long + "openai/gpt-5", "openai/gpt-5"))
        assertEquals(535, PickerModels.shownCount(PickerChoice.ALL, long + "openai/gpt-5", "openai/gpt-5"))
    }

    @Test
    fun `settings saved before the field read with no choices, and a choice round-trips`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val old = json.decodeFromString(AppSettings.serializer(), """{"providers":[],"favoriteModels":[{"providerId":"r","model":"m"}]}""")
        assertEquals(emptyMap(), old.pickerModels)
        val withChoice = old.copy(pickerModels = mapOf("r" to PickerChoice(chosen = listOf("a", "b")), "a" to PickerChoice.ALL))
        assertEquals(withChoice, json.decodeFromString(AppSettings.serializer(), json.encodeToString(AppSettings.serializer(), withChoice)))
        // A choice written without its defaults (or by a later version with more fields) still reads.
        val partial = json.decodeFromString(AppSettings.serializer(), """{"pickerModels":{"r":{"chosen":["a"],"later":1},"a":{"all":true}}}""")
        assertEquals(PickerChoice(chosen = listOf("a")), partial.pickerModels["r"])
        assertEquals(PickerChoice.ALL, partial.pickerModels["a"])
    }
}
