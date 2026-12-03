package dev.locus.core.data.repository

import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.ProjectEntity
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.PickerChange
import dev.locus.core.model.PickerChoice
import dev.locus.core.model.ProviderConfig
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "Your models" seeded when a provider's long list first loads (docs/design/model-picker.md): every model
 * something uses, chats' and projects' included; short lists and choices already made are left alone.
 */
class PickerSeedTest {
    private val router = ProviderConfig("r", "Router", ApiFormat.OPENAI_CHAT, "https://router.test/v1", "openai/gpt-5", requiresKey = false)
    private val small = ProviderConfig("s", "Small", ApiFormat.OPENAI_CHAT, "https://small.test/v1", "tiny-1", requiresKey = false)

    private fun TestScope.graph(settings: AppSettings) = TestGraph(backgroundScope, settings).apply {
        http = { req ->
            val count = if (req.url.host == "router.test") 300 else 5
            val ids = (1..count).joinToString(",") { """{"id":"vendor/m$it"}""" }
            respond("""{"data":[$ids]}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    }

    /** Real time: the lists load on the graph's own threads. */
    private suspend fun <T> waiting(block: suspend () -> T): T =
        withContext(Dispatchers.Default.limitedParallelism(1)) { withTimeout(10_000) { block() } }

    private suspend fun TestGraph.listsLoaded(vararg ids: String) =
        waiting { directory.lists.first { m -> ids.all { m[it] != null && m[it] != ModelList.Loading } } }.also { m ->
            ids.forEach { assertTrue(m[it] is ModelList.Loaded, "$it: ${m[it]}") }
        }

    @Test
    fun `a long list is seeded with what chats, projects and settings use, and a short one stores nothing`() = runTest {
        val g = graph(
            AppSettings(
                providers = listOf(router, small),
                favoriteModels = listOf(ModelRef("r", "google/gemini-3-pro")),
                fallbackModels = listOf(ModelRef("r", "meta/llama-5")),
            ),
        )
        g.database.conversationDao.upsert(ConversationEntity("c1", "c1", "r", "system", 1L, 1L, modelOverride = "chat/override"))
        g.database.conversationDao.upsert(ConversationEntity("c2", "c2", "s", "system", 1L, 1L, modelOverride = "other/provider"))
        g.database.projectDao.upsert(ProjectEntity("p1", "P", "projects/p", "r", "project/model", "r", "project/helper", "PROJECT_AND_GLOBAL", 1L, 1L))

        g.directory.prepare()
        g.listsLoaded("r", "s")
        val stored = waiting { g.settingsRepository.settings.first { "r" in it.pickerModels } }.pickerModels
        assertEquals(
            setOf("openai/gpt-5", "google/gemini-3-pro", "meta/llama-5", "chat/override", "project/model", "project/helper"),
            stored.getValue("r").chosen.toSet(),
        )
        assertFalse(stored.getValue("r").all)
        assertFalse("s" in stored, "a short list keeps listing every model, with nothing stored")
    }

    @Test
    fun `a choice already made is never replaced by the seed`() = runTest {
        val mine = PickerChoice(chosen = listOf("vendor/m7"))
        val g = graph(AppSettings(providers = listOf(router), pickerModels = mapOf("r" to mine), favoriteModels = listOf(ModelRef("r", "x"))))
        g.directory.prepare()
        g.listsLoaded("r")
        g.settingsRepository.changePickerModels("r", null, PickerChange.Add("vendor/m8"))
        assertEquals(listOf("vendor/m7", "vendor/m8"), g.settingsRepository.current().pickerModels.getValue("r").chosen)
    }

    @Test
    fun `removing a provider forgets its choice`() = runTest {
        val g = graph(AppSettings(providers = listOf(router, small), pickerModels = mapOf("r" to PickerChoice(chosen = listOf("a")))))
        g.settingsRepository.deleteProvider("r")
        assertTrue(g.settingsRepository.current().pickerModels.isEmpty())
    }
}
