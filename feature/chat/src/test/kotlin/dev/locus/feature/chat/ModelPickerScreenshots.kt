package dev.locus.feature.chat

import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PickerChoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import org.junit.Test

/**
 * The model sheet with "your models" (docs/design/model-picker.md): an aggregator listing 300 models next to a
 * provider with three.
 */
class ModelPickerScreenshots : ScreenshotTest() {
    private val router = chatProvider(ProviderConfig("r", "OpenRouter", ApiFormat.OPENAI_CHAT, "https://openrouter.ai/api/v1", "openai/gpt-5"))
    private val providers = listOf(Fx.anthropic, router)
    private val big = ModelList.Loaded(aggregatorModels())
    private val chosen = listOf(
        "anthropic/claude-sonnet-5-5", "google/gemini-3-pro", "deepseek/deepseek-v4", "meta-llama/llama-4-maverick",
        "qwen/qwen3-coder", "mistralai/mistral-large-3", "x-ai/grok-5",
    )

    private fun settings(
        yours: List<String> = chosen,
        list: ModelList = big,
        model: String = "openai/gpt-5",
    ) = ComposerSettings(
        provider = router,
        providers = providers,
        controls = ChatControls(model = model),
        picker = ModelPickerData(
            lists = mapOf("a" to Fx.lists.getValue("a"), "r" to list),
            favorites = listOf(ModelRef("a", "claude-sonnet-5-5"), ModelRef("r", "google/gemini-3-pro")),
            recents = listOf(ModelRef("r", "deepseek/deepseek-v4"), ModelRef("a", "claude-haiku-5")),
            yours = mapOf("a" to PickerChoice.ALL, "r" to PickerChoice(chosen = yours)),
        ),
    )

    @androidx.compose.runtime.Composable
    private fun sheet(s: ComposerSettings) = ModelSheet(s, onPick = { _, _ -> }, onOpen = {}, onToggleFavorite = {}, onEnableCatalog = {}, onDismiss = {})

    /** A chat on the big provider: favourites, recents, then its default and seven chosen models ("8 of 300 models"). */
    @Test
    fun chosen() = snap("sheet-model-chosen", heightDp = 2500) { sheet(settings()) }

    /** Nothing chosen beyond the default: the card suggests adding models. */
    @Test
    fun onlyDefault() = snap("sheet-model-only-default", heightDp = 1900) { sheet(settings(yours = emptyList())) }

    /** A search: chosen matches under the provider, the rest under Other models with their + buttons. */
    @Test
    fun searchOther() = snapAfter("sheet-model-search-other", listOf(Step.Type("llama", 0)), heightDp = 1500) { sheet(settings()) }

    /** Offline: the list failed, the chosen models are still listed, with Try again. */
    @Test
    fun listFailed() = snap("sheet-model-list-failed", heightDp = 2400) {
        sheet(settings(list = ModelList.Failed("Unable to resolve host \"openrouter.ai\"")))
    }
}

/**
 * About 300 ids as an aggregator lists them: vendor/family, with some ":free" variants, vision and tool calling
 * on some and windows from 8K to 1M.
 */
internal fun aggregatorModels(): List<RemoteModel> {
    val named = listOf(
        RemoteModel("openai/gpt-5", "OpenAI: GPT-5", contextWindow = 400_000, tools = true, vision = true),
        RemoteModel("anthropic/claude-sonnet-5-5", "Anthropic: Claude Sonnet 5.5", contextWindow = 1_000_000, tools = true, vision = true),
        RemoteModel("google/gemini-3-pro", "Google: Gemini 3 Pro", contextWindow = 1_048_576, tools = true, vision = true),
        RemoteModel("deepseek/deepseek-v4", "DeepSeek: DeepSeek V4", contextWindow = 163_840, tools = true),
        RemoteModel("meta-llama/llama-4-maverick", "Meta: Llama 4 Maverick", contextWindow = 1_048_576, tools = true, vision = true),
        RemoteModel("meta-llama/llama-4-maverick:free", "Meta: Llama 4 Maverick (free)", contextWindow = 128_000, tools = true),
        RemoteModel("meta-llama/llama-3.3-70b-instruct", "Meta: Llama 3.3 70B Instruct", contextWindow = 131_072, tools = true),
        RemoteModel("meta-llama/llama-3.2-11b-vision-instruct:free", "Meta: Llama 3.2 11B Vision (free)", contextWindow = 131_072, vision = true),
        RemoteModel("qwen/qwen3-coder", "Qwen: Qwen3 Coder", contextWindow = 262_144, tools = true),
        RemoteModel("mistralai/mistral-large-3", "Mistral: Mistral Large 3", contextWindow = 131_072, tools = true),
        RemoteModel("x-ai/grok-5", "xAI: Grok 5", contextWindow = 256_000, tools = true, vision = true),
    )
    val vendors = listOf("openai", "anthropic", "google", "mistralai", "qwen", "cohere", "nousresearch", "microsoft", "amazon", "z-ai", "moonshotai", "baidu")
    val families = listOf("chat", "instruct", "coder", "vision", "mini", "large", "flash", "turbo")
    val windows = listOf(8_192, 32_768, 131_072, 200_000, 1_000_000)
    val filler = (1..289).map { i ->
        val vendor = vendors[i % vendors.size]
        val family = families[(i / vendors.size) % families.size]
        val free = i % 9 == 0
        RemoteModel(
            id = "$vendor/$family-${i / 3 + 1}.${i % 3}" + if (free) ":free" else "",
            contextWindow = windows[i % windows.size],
            tools = if (i % 4 == 0) null else i % 3 != 0,
            vision = family == "vision" || i % 7 == 0,
        )
    }
    return named + filler
}
