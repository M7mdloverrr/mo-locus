package dev.locus.core.ui

import dev.locus.core.llm.ModelCapabilities
import dev.locus.core.llm.RemoteModel
import dev.locus.core.llm.Support
import dev.locus.core.model.ModelPrice
import dev.locus.core.model.PickerChoice
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The model browser's rows, search and quick filters (docs/design/model-picker.md). */
class ModelBrowserTest {
    private val models = listOf(
        RemoteModel("openai/gpt-5", "GPT-5", contextWindow = 400_000, tools = true, vision = true),
        RemoteModel("meta/llama-5:free", "Llama 5 (free)", contextWindow = 32_000, tools = true),
        RemoteModel("google/gemini-3-pro", "Gemini 3 Pro", contextWindow = 1_000_000, vision = true),
        RemoteModel("tiny/chat", "Tiny chat"),
    )
    private val describe = { id: String, listed: RemoteModel? ->
        ModelCapabilities(
            tools = Support.of(listed?.tools),
            vision = Support.of(listed?.vision),
            contextWindow = listed?.contextWindow,
        ) to isFreeModel(id, null)
    }
    private val choosing = PickerChoice(chosen = listOf("google/gemini-3-pro", "retired/model"))

    @Test
    fun `rows tick the chosen models and the default, and keep chosen ids the list lacks`() {
        val rows = browserRows(models, choosing, default = "openai/gpt-5", describe)
        assertEquals(listOf("retired/model", "openai/gpt-5", "meta/llama-5:free", "google/gemini-3-pro", "tiny/chat"), rows.map { it.id })
        assertEquals(setOf("retired/model", "openai/gpt-5", "google/gemini-3-pro"), rows.filter { it.chosen }.map { it.id }.toSet())
        assertFalse(rows.first().listed)
        assertTrue(rows.single { it.id == "openai/gpt-5" }.isDefault)
        assertEquals("Gemini 3 Pro", rows.single { it.id == "google/gemini-3-pro" }.title)
    }

    @Test
    fun `while every model is listed all are ticked, and before the list loads the chosen ones still show`() {
        assertTrue(browserRows(models, PickerChoice.ALL, "openai/gpt-5", describe).all { it.chosen })
        val offline = browserRows(null, choosing, "openai/gpt-5", describe)
        assertEquals(listOf("openai/gpt-5", "google/gemini-3-pro", "retired/model"), offline.map { it.id })
        assertTrue(offline.all { it.listed }, "unknown, not missing, while the list can't load")
        assertEquals(listOf("openai/gpt-5"), browserRows(null, PickerChoice.ALL, "openai/gpt-5", describe).map { it.id })
    }

    @Test
    fun `search matches every word of the name or id, and filters combine`() {
        val rows = browserRows(models, choosing, "openai/gpt-5", describe)
        assertEquals(listOf("google/gemini-3-pro"), filterBrowserRows(rows, "gemini pro", emptySet()).map { it.id })
        assertEquals(listOf("openai/gpt-5", "meta/llama-5:free"), filterBrowserRows(rows, "", setOf(BrowserFilter.TOOLS)).map { it.id })
        assertEquals(listOf("openai/gpt-5"), filterBrowserRows(rows, "", setOf(BrowserFilter.TOOLS, BrowserFilter.VISION)).map { it.id })
        assertEquals(listOf("openai/gpt-5", "google/gemini-3-pro"), filterBrowserRows(rows, "", setOf(BrowserFilter.LONG_CONTEXT)).map { it.id })
        assertEquals(listOf("meta/llama-5:free"), filterBrowserRows(rows, "", setOf(BrowserFilter.FREE)).map { it.id })
        assertEquals(listOf("retired/model", "openai/gpt-5", "google/gemini-3-pro"), filterBrowserRows(rows, "", setOf(BrowserFilter.YOURS)).map { it.id })
        assertEquals(emptyList(), filterBrowserRows(rows, "claude", emptySet()))
    }

    @Test
    fun `only filters some model passes are offered, and Your models only while choosing`() {
        val rows = browserRows(models, choosing, "openai/gpt-5", describe)
        assertEquals(BrowserFilter.entries.toList(), browserFilters(rows, choosing))
        val unknown = browserRows(listOf(RemoteModel("a"), RemoteModel("b")), PickerChoice.ALL, "a")
        assertEquals(emptyList(), browserFilters(unknown, PickerChoice.ALL))
    }

    @Test
    fun `free means an OpenRouter free variant or a catalogue price of nothing`() {
        assertTrue(isFreeModel("x/y:free", null))
        assertTrue(isFreeModel("x/y", ModelPrice(input = 0.0, output = 0.0)))
        assertFalse(isFreeModel("x/y", ModelPrice(input = 0.0, output = 1.0)))
        assertFalse(isFreeModel("x/y", null))
    }
}
