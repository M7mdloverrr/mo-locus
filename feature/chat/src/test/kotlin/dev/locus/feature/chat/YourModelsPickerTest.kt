package dev.locus.feature.chat

import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.ModelRequirements
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PickerChoice
import dev.locus.core.model.ProviderConfig
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The model sheet with "your models" (docs/design/model-picker.md): a provider with hundreds of models lists only
 * the chosen ones, search still reaches every model, and nothing a chat, Compare or Run with uses is ever hidden.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class YourModelsPickerTest {
    private val anthropic = chatProvider(ProviderConfig("a", "Anthropic", ApiFormat.ANTHROPIC_MESSAGES, "https://api.anthropic.com", "claude-opus-5-5"))
    private val router = chatProvider(ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "openai/gpt-5"))
    private val providers = listOf(anthropic, router)
    private val routerModels = listOf(
        RemoteModel("openai/gpt-5", "GPT-5", tools = true),
        RemoteModel("anthropic/claude-sonnet-5-5", "Claude Sonnet 5.5", tools = true),
        RemoteModel("google/gemini-3-pro", "Gemini 3 Pro", tools = true),
        RemoteModel("acme/no-tools-7b", "Acme No Tools 7B", tools = false),
    ) + (1..530).map { RemoteModel("vendor/model-$it") }
    private val lists = mapOf(
        "a" to ModelList.Loaded(listOf(RemoteModel("claude-haiku-5"), RemoteModel("claude-opus-5-5"))),
        "r" to ModelList.Loaded(routerModels),
    )
    private val yours = mapOf("a" to PickerChoice.ALL, "r" to PickerChoice(chosen = listOf("google/gemini-3-pro", "openai/gpt-5", "retired/model")))

    private fun build(
        query: String = "",
        current: String = "a",
        controls: ChatControls = ChatControls(model = "claude-opus-5-5"),
        lists: Map<String, ModelList> = this.lists,
        yours: Map<String, PickerChoice> = this.yours,
        favorites: List<ModelRef> = emptyList(),
        recents: List<ModelRef> = emptyList(),
        needs: ModelRequirements? = null,
    ) = buildModelPicker(providers, lists, current, controls, favorites, recents, query, needs = needs, yours = yours)

    private fun List<PickerSection>.layout() = map { s -> s.key to s.rows.map { "${it.ref.providerId}:${it.id}" } }

    @Test
    fun `a choosing provider lists its default and chosen models in the list's order, an all provider every model`() {
        val sections = build()
        assertEquals(
            listOf(
                "a" to listOf("a:claude-opus-5-5", "a:claude-haiku-5"),
                "r" to listOf("r:openai/gpt-5", "r:google/gemini-3-pro", "r:retired/model"),
            ),
            sections.layout(),
        )
        val r = sections.single { it.key == "r" }
        assertTrue(r.choosing)
        assertEquals(2 to 534, r.shown to r.total)
        assertTrue(r.rows.single { it.id == "retired/model" }.unlisted)
        assertFalse(sections.single { it.key == "a" }.choosing)
        // Without a stored or seeded choice, every model is listed as before (capped as before).
        assertEquals(MAX_MODELS_PER_PROVIDER, build(yours = emptyMap()).single { it.key == "r" }.rows.size)
    }

    @Test
    fun `nothing chosen beyond the default says so`() {
        val r = build(yours = mapOf("r" to PickerChoice(chosen = listOf("openai/gpt-5")))).single { it.key == "r" }
        assertTrue(r.onlyDefault)
        assertEquals(listOf("openai/gpt-5"), r.rows.map { it.id })
        assertFalse(build().single { it.key == "r" }.onlyDefault)
    }

    @Test
    fun `the chat's model stays listed, ticked, even when it isn't one of your models`() {
        val sections = build(current = "r", controls = ChatControls(model = "vendor/model-77"))
        val rows = sections.single { it.key == "r" }.rows
        assertEquals("vendor/model-77", rows[1].id)
        assertTrue(rows[1].selected)
        // It's in the provider's list, so it isn't flagged as unlisted.
        assertFalse(rows[1].inUseOnly)
        val gone = build(current = "r", controls = ChatControls(model = "gone/model")).single { it.key == "r" }.rows
        assertTrue(gone.single { it.id == "gone/model" }.inUseOnly)
    }

    @Test
    fun `while the list loads or failed, your models are still listed`() {
        val failed = lists + ("r" to ModelList.Failed("offline"))
        val r = build(lists = failed).single { it.key == "r" }
        assertEquals(listOf("openai/gpt-5", "google/gemini-3-pro", "retired/model"), r.rows.map { it.id })
        assertFalse(r.rows.any { it.unlisted }, "unknown until the list loads")
        assertEquals(ModelList.Failed("offline"), r.list)
    }

    @Test
    fun `search finds models outside your models in their own group, which can be picked and added`() {
        val sections = build(query = "claude sonnet")
        assertEquals(
            listOf(OTHERS_KEY to listOf("r:anthropic/claude-sonnet-5-5")),
            sections.filter { it.rows.isNotEmpty() }.layout(),
        )
        val other = sections.single { it.key == OTHERS_KEY }.rows.single()
        assertTrue(other.outside)
        assertTrue(other.pickable)
        // Matches inside your models stay under their provider, not repeated as others.
        val gemini = build(query = "gemini")
        assertEquals(listOf("r" to listOf("r:google/gemini-3-pro")), gemini.filter { it.rows.isNotEmpty() }.layout())
    }

    @Test
    fun `others are capped with a count, favourites aren't repeated, all providers add none`() {
        val many = build(query = "vendor")
        val others = many.single { it.key == OTHERS_KEY }
        assertEquals(MAX_MODELS_PER_PROVIDER, others.rows.size)
        assertEquals(530 - MAX_MODELS_PER_PROVIDER, others.more)
        val starred = build(query = "sonnet", favorites = listOf(ModelRef("r", "anthropic/claude-sonnet-5-5")))
        assertEquals(listOf(FAVORITES_KEY to listOf("r:anthropic/claude-sonnet-5-5")), starred.filter { it.rows.isNotEmpty() }.layout())
        assertTrue(build(query = "haiku").none { it.key == OTHERS_KEY })
    }

    @Test
    fun `compare and run-with keep their rules in the others group`() {
        val needs = compareNeeds(ModelRequirements(tools = false, contextTokens = 2_000), chatOnly = false)
        val compare = build(query = "acme", needs = needs).forCompare(null).single { it.key == OTHERS_KEY }.rows.single()
        assertFalse(compare.pickable, "a model known not to call tools can't be the second model of a chat with tools")
        val plan = build(query = "sonnet", needs = needs).forPlanRun(ModelRef("r", "anthropic/claude-sonnet-5-5")).single { it.key == OTHERS_KEY }.rows.single()
        assertTrue(plan.selected)
        assertTrue(plan.pickable)
        // Without a search, the second model picked from outside your models is still listed under its provider.
        val second = ModelRef("r", "vendor/model-9")
        val kept = buildModelPicker(providers, lists, "a", ChatControls(model = "claude-opus-5-5"), emptyList(), emptyList(), needs = needs, yours = yours, keep = second)
            .forCompare(second).single { it.key == "r" }.rows
        assertTrue(kept.single { it.ref == second }.selected)
    }

    @Test
    fun `the provider line counts your models of the list`() {
        val res = ApplicationProvider.getApplicationContext<android.content.Context>().resources
        assertEquals("Default: openai/gpt-5 · 2 of 534 models", providerStatus(res, lists["r"], "openai/gpt-5", 2 to 534))
        assertEquals("Default: openai/gpt-5 · 534 models", providerStatus(res, lists["r"], "openai/gpt-5"))
        assertEquals("Default: openai/gpt-5", providerStatus(res, ModelList.Loading, "openai/gpt-5", 2 to 534))
    }
}
