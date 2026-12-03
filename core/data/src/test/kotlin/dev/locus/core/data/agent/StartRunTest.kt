package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a run takes a chat and what it does after its first turn: nothing runs in an imported chat, a message
 * queued during a turn that failed waits for the user, a helper's report that came in during the turn is added
 * and the agent continues, and a report that arrives later while Android refuses the service waits for a tap.
 * Pinned before AgentRunner.startRun is split (#359).
 */
class StartRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW),
    )

    private fun TestGraph.chatRequests() = requests.count { it.url.host == "llm.test" }

    private fun body(request: io.ktor.client.request.HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.sse(text: String) =
        respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    private suspend fun <T> real(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(20_000) { block() } }

    private val spawn = ScriptedProvider.toolCall(
        "s1", "agent_spawn",
        buildJsonObject {
            put("type", "researcher")
            put("task", RIDDLE)
            put("background", true)
        }.toString(),
    )

    @Test
    fun `nothing runs in an imported chat`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { respond("", HttpStatusCode.NotFound) }
        val chat = g.importChat(ChatImportSource.CHATGPT, "abc", "Trip ideas", listOf("Where to go?", "Lisbon."))
        val runner = g.runner
        runCurrent()

        runner.resume(chat)
        runCurrent()

        assertEquals(0, g.chatRequests())
        assertFalse(runner.states.value[chat]?.running == true)
        assertEquals(listOf(Role.USER, Role.ASSISTANT), g.conversations.history(chat).map { it.role })
    }

    @Test
    fun `a message queued during a turn that fails waits for the user`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host == "llm.test") {
                asked.complete(Unit)
                release.await()
                respond("""{"error":{"message":"bad request"}}""", HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "first")
        real { asked.await() }
        runner.send(chat, "second")
        real { runner.states.first { it[chat]?.queued?.size == 1 } }
        release.complete(Unit)

        val done = real { runner.states.first { it[chat]?.running == false } }.getValue(chat)
        assertNotNull(done.error)
        assertEquals(listOf("second"), done.queued.map { it.text })
        assertEquals(1, g.chatRequests())
        assertEquals(1, g.conversations.history(chat).count { it.role == Role.USER })
    }

    @Test
    fun `a helper's report that came in during the turn is added when it ends, and the agent continues`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "[sub-agent report]" in sent -> sse(ScriptedProvider.text("The answer is 42."))
                    "\"tool_call_id\":\"s1\"" in sent -> {
                        // The parent's turn ends only once the helper's report is waiting.
                        while (!g.subagents.engine.hasUncollected(chat)) delay(10)
                        sse(ScriptedProvider.text("A helper is on it."))
                    }
                    RIDDLE in sent -> sse(ScriptedProvider.text("Finding: 42."))
                    else -> sse(spawn)
                }
            }
        }
        val runner = g.runner
        runCurrent()

        runner.send(chat, "solve the riddle")
        real { runner.states.first { it[chat]?.running == false && g.conversations.history(chat).lastOrNull()?.text == "The answer is 42." } }

        val history = g.conversations.history(chat)
        assertEquals(1, history.count { it.role == Role.USER && "[sub-agent report]" in it.text })
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER, Role.ASSISTANT), history.map { it.role })
        assertFalse(g.subagents.engine.hasUncollected(chat))
        assertNull(runner.states.value.getValue(chat).error)
    }

    @Test
    fun `a helper's report after the turn waits for a tap when Android refuses the service`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val helperAsked = CompletableDeferred<Unit>()
        val releaseHelper = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "\"tool_call_id\":\"s1\"" in sent -> sse(ScriptedProvider.text("A helper is on it."))
                    RIDDLE in sent -> {
                        helperAsked.complete(Unit)
                        releaseHelper.await()
                        sse(ScriptedProvider.text("Finding: 42."))
                    }
                    else -> sse(spawn)
                }
            }
        }
        val runner = g.runner
        val posted = mutableListOf<Pair<String, String>>()
        runner.onBackgroundStartRefused = { id, title, _ -> posted += id to dev.locus.core.data.EnglishResources.render(title) }
        runCurrent()

        runner.send(chat, "solve the riddle")
        real { helperAsked.await() }
        real { runner.states.first { it[chat]?.running == false && g.conversations.history(chat).lastOrNull()?.text == "A helper is on it." } }
        g.context.refuseForegroundServices = true
        releaseHelper.complete(Unit)

        val waiting = real { runner.states.first { it[chat]?.interrupted == true } }.getValue(chat)
        assertFalse(waiting.running)
        assertEquals(RunNote.BackgroundRefused(helper = true), waiting.noticeNote)
        assertEquals(chat, posted.single().first)
        assertEquals(3, g.chatRequests())
        assertTrue(g.subagents.engine.hasUncollected(chat), "the report waits for Continue")
    }

    private companion object {
        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
    }
}
