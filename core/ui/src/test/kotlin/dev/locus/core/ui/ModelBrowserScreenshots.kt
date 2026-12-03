package dev.locus.core.ui

import androidx.compose.runtime.Composable
import dev.locus.core.data.repository.ModelList
import dev.locus.core.llm.RemoteModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.PickerChoice
import dev.locus.core.screenshot.ScreenshotTest
import dev.locus.core.screenshot.Step
import org.junit.Test

/** "Models in the picker" (docs/design/model-picker.md) over an aggregator's 300 models. */
class ModelBrowserScreenshots : ScreenshotTest() {
    private val router = BrowserProvider("r", "OpenRouter", "https://openrouter.ai/api/v1", ApiFormat.OPENAI_CHAT, "openai/gpt-5")
    private val chosen = PickerChoice(
        chosen = listOf("anthropic/claude-sonnet-5-5", "google/gemini-3-pro", "deepseek/deepseek-v4", "meta-llama/llama-4-maverick", "x-ai/grok-5"),
    )

    @Composable
    private fun sheet(list: ModelList?, choice: PickerChoice = chosen) =
        ModelBrowserSheet(router, list, choice, catalog = null, onChange = {}, onRetry = {}, onDismiss = {})

    @Test
    fun browser() = snap("model-browser", heightDp = 1400) { sheet(ModelList.Loaded(models())) }

    /** Free on, and a search: the free Llama variants. */
    @Test
    fun filtered() = snapAfter("model-browser-filtered", listOf(Step.Tap("Free"), Step.Type("llama", 0)), heightDp = 1000) {
        sheet(ModelList.Loaded(models()))
    }

    @Test
    fun loading() = snap("model-browser-loading", heightDp = 900) { sheet(ModelList.Loading) }

    /** Offline: the chosen models stay listed, so they can still be removed. */
    @Test
    fun failed() = snap("model-browser-failed", heightDp = 1100) { sheet(ModelList.Failed("Unable to resolve host \"openrouter.ai\"")) }

    private fun models(): List<RemoteModel> {
        val named = listOf(
            RemoteModel("openai/gpt-5", "OpenAI: GPT-5", contextWindow = 400_000, tools = true, vision = true),
            RemoteModel("anthropic/claude-sonnet-5-5", "Anthropic: Claude Sonnet 5.5", contextWindow = 1_000_000, tools = true, vision = true),
            RemoteModel("google/gemini-3-pro", "Google: Gemini 3 Pro", contextWindow = 1_048_576, tools = true, vision = true),
            RemoteModel("deepseek/deepseek-v4", "DeepSeek: DeepSeek V4", contextWindow = 163_840, tools = true),
            RemoteModel("meta-llama/llama-4-maverick", "Meta: Llama 4 Maverick", contextWindow = 1_048_576, tools = true, vision = true),
            RemoteModel("meta-llama/llama-4-maverick:free", "Meta: Llama 4 Maverick (free)", contextWindow = 128_000, tools = true),
            RemoteModel("meta-llama/llama-3.3-70b-instruct:free", "Meta: Llama 3.3 70B Instruct (free)", contextWindow = 131_072, tools = true),
            RemoteModel("meta-llama/llama-3.2-11b-vision-instruct:free", "Meta: Llama 3.2 11B Vision (free)", contextWindow = 131_072, vision = true),
            RemoteModel("x-ai/grok-5", "xAI: Grok 5", contextWindow = 256_000, tools = true, vision = true),
        )
        val vendors = listOf("openai", "anthropic", "google", "mistralai", "qwen", "cohere", "nousresearch", "microsoft", "amazon", "z-ai", "moonshotai", "baidu")
        val families = listOf("chat", "instruct", "coder", "vision", "mini", "large", "flash", "turbo")
        val windows = listOf(8_192, 32_768, 131_072, 200_000, 1_000_000)
        return named + (1..291).map { i ->
            RemoteModel(
                id = "${vendors[i % vendors.size]}/${families[(i / vendors.size) % families.size]}-${i / 3 + 1}.${i % 3}" + if (i % 9 == 0) ":free" else "",
                contextWindow = windows[i % windows.size],
                tools = if (i % 4 == 0) null else i % 3 != 0,
                vision = i % 7 == 0,
            )
        }
    }
}
