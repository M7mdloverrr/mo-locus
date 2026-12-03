package dev.locus.core.data.agent

import dev.locus.core.agent.Compaction
import dev.locus.core.agent.Rewind
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.HelperPrompts
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Editing a chat's history at the runner (no view model): Rewind here (mid-call cuts, what it clears, the note the
 * agent reads with files the user undid, rewinds that merge), Summarise from here and Compact now when they fail
 * or can't run, the compaction request, and editing a summary. Pins the behaviour before the history edits move
 * out of AgentRunner (#359); RewindFlowTest in feature/chat covers the files and the happy paths end to end.
 */
class HistoryEditsTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Reply(val body: String, val hold: CompletableDeferred<Unit>? = null) {
        val asked = CompletableDeferred<Unit>()
    }

    private fun TestGraph.replies(vararg replies: Reply) {
        val queue = ArrayDeque(replies.toList())
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: error("No scripted reply left")
                next.asked.complete(Unit)
                next.hold?.await()
                respond(next.body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
    }

    private fun TestGraph.replies(vararg bodies: String) = replies(*bodies.map { Reply(it) }.toTypedArray())

    private fun TestGraph.bodies(): List<String> =
        requests.filter { it.url.host == "llm.test" }.map { (it.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty() }

    /** A request's messages, each as JSON text. */
    private fun messagesOf(body: String): List<String> = (Json.parseToJsonElement(body).jsonObject["messages"] as JsonArray).map { it.toString() }

    /** Every string in a request, unescaped: the texts the model reads. */
    private fun textsOf(body: String): List<String> {
        fun walk(e: JsonElement): List<String> = when (e) {
            is JsonObject -> e.values.flatMap(::walk)
            is JsonArray -> e.flatMap(::walk)
            is JsonPrimitive -> if (e.isString) listOf(e.content) else emptyList()
        }
        return walk(Json.parseToJsonElement(body))
    }

    private class Fixture(val graph: TestGraph, val chat: String) {
        val runner get() = graph.runner
        suspend fun state(until: (RunState) -> Boolean): RunState = runner.states.first { until(it[chat] ?: RunState()) }[chat] ?: RunState()
        suspend fun history() = graph.conversations.history(chat)
        val requests get() = graph.requests.count { it.url.host == "llm.test" }
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.runner
        runCurrent()
        return Fixture(g, chat)
    }

    private var clock = 1_000L

    private suspend fun Fixture.user(text: String) = graph.conversations.appendUserMessage(chat, text)

    private suspend fun Fixture.reply(id: String, vararg parts: Part): Message =
        Message(id, chat, Role.ASSISTANT, parts.toList(), clock++).also { graph.conversations.append(it) }

    private suspend fun Fixture.result(id: String, callId: String, tool: String) =
        graph.conversations.append(Message(id, chat, Role.TOOL, listOf(Part.ToolResult(callId, tool, "Deployed.", decision = ApprovalDecision.AUTO_ALLOWED)), clock++))

    private val deploy = Part.ToolCall("k1", "deploy_site", """{"url":"https://example.test/site"}""")

    @Test
    fun `rewind to a point the chat left mid-call answers its calls, offers Continue, gives back the draft and clears the chat's messages`() = runTest {
        val f = fixture()
        f.user("plan the site")
        f.reply("a1", Part.Text("Here's a plan."))
        f.user("deploy it")
        f.reply("a2", deploy)
        // The user wrote again before the call had a result (this branch never got one).
        val later = f.user("never mind")
        f.reply("a3", Part.Text("Okay."))
        // A failed Summarise from here leaves an error on the chat; the rewind clears it.
        f.runner.summariseFrom(f.chat, "not-a-message", null)
        val failed = f.state { !it.running && it.errorNote != null }
        assertEquals(RunNote.SummariseFailed("there's nothing to summarise from that message (SUMMARISED)"), failed.errorNote)
        assertEquals(0, f.requests)

        val rewound = assertNotNull(f.runner.rewind(f.chat, later.id))
        assertEquals("never mind", rewound.draft)
        assertTrue(rewound.outcome.restored.isEmpty())
        assertTrue(rewound.outcome.skipped.isEmpty())
        val path = f.history()
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.USER, Role.ASSISTANT, Role.TOOL), path.map { it.role })
        assertEquals("a2", path[3].id)
        val answer = path.last().toolResults.single()
        assertEquals("k1", answer.callId)
        assertTrue(answer.isError)
        val state = f.state { true }
        assertTrue(state.interrupted)
        assertNull(state.error)
        assertNull(state.errorNote)
        assertNull(state.failure)
        assertNull(state.summaryDraft)
        assertTrue(state.reviewerBlocks.isEmpty())
        assertTrue(state.suggestions.isEmpty())
        assertEquals(RunNote.Rewound(0, 0), state.noticeNote)
        assertFalse(state.running)
        // Nothing was deleted: the old continuation is still stored.
        assertTrue(f.graph.database.messageDao.tree(f.chat).any { it.message.id == "a3" })
    }

    @Test
    fun `the next request tells the agent about the rewind first, then files the user undid, once`() = runTest {
        val f = fixture()
        f.user("plan the site")
        f.reply("a1", Part.Text("Here's a plan."))
        val ask = f.user("deploy it")
        f.reply("a2", deploy)
        f.result("t2", "k1", "deploy_site")
        f.reply("a3", Part.Text("Deployed."))

        val preview = assertNotNull(f.runner.previewRewind(f.chat, ask.id))
        assertEquals(ask.id, preview.messageId)
        assertTrue(preview.userMessage)
        assertEquals("deploy it", preview.draft)
        assertTrue(preview.files.isEmpty())
        assertEquals(listOf(Rewind.Effect(Rewind.EffectKind.OTHER, "deploy_site", "https://example.test/site")), preview.effects)
        // Looking changed nothing.
        assertEquals(6, f.history().size)

        f.runner.noteUndo(f.chat, listOf("notes.txt"))
        f.runner.noteUndo(f.chat, listOf("notes.txt", "todo.md"))
        assertEquals("deploy it", assertNotNull(f.runner.rewind(f.chat, ask.id)).draft)
        assertEquals(2, f.history().size)

        f.graph.replies(ScriptedProvider.text("Holding off."), ScriptedProvider.text("Still holding."))
        f.runner.send(f.chat, "hold off")
        f.state { !it.running && f.requests == 1 }
        val note = ModeNote.rewound(emptyList(), emptyList(), listOf("deploy_site: https://example.test/site")) + " " +
            ModeNote.userUndid(listOf("notes.txt", "todo.md"))
        val texts = textsOf(f.graph.bodies().single())
        assertTrue(texts.any { note in it }, texts.joinToString("\n"))

        // Told once: the next message carries neither note.
        f.runner.send(f.chat, "and now?")
        f.state { !it.running && f.requests == 2 }
        val next = f.graph.bodies().last()
        assertEquals(1, textsOf(next).count { "The user rewound the chat to this point." in it })
        assertEquals(1, textsOf(next).count { "notes.txt, todo.md" in it })
    }

    @Test
    fun `two rewinds before the next request reach the agent as one note`() = runTest {
        val f = fixture()
        f.user("plan the site")
        f.reply("a1", Part.Text("Here's a plan."))
        val ask = f.user("deploy it")
        f.reply("a2", deploy)
        f.result("t2", "k1", "deploy_site")
        f.reply("a3", Part.Text("Deployed."))
        val again = f.user("deploy the docs too")
        f.reply("a4", Part.ToolCall("k2", "deploy_site", """{"url":"https://example.test/docs"}"""))
        f.result("t4", "k2", "deploy_site")
        f.reply("a5", Part.Text("Deployed the docs."))

        assertEquals("deploy the docs too", f.runner.rewind(f.chat, again.id)?.draft)
        assertEquals("deploy it", f.runner.rewind(f.chat, ask.id)?.draft)

        f.graph.replies(ScriptedProvider.text("Holding off."))
        f.runner.send(f.chat, "hold off")
        f.state { !it.running && f.requests == 1 }
        val note = ModeNote.rewound(emptyList(), emptyList(), listOf("deploy_site: https://example.test/docs", "deploy_site: https://example.test/site"))
        val texts = textsOf(f.graph.bodies().single())
        assertTrue(texts.any { note in it }, texts.joinToString("\n"))
        assertEquals(1, texts.count { "The user rewound the chat to this point." in it })
    }

    @Test
    fun `rewind isn't offered on the first message or off the branch, and waits for no run`() = runTest {
        val f = fixture()
        val first = f.user("plan the site")
        f.reply("a1", Part.Text("Here's a plan."))
        val second = f.user("deploy it")
        f.reply("a2", Part.Text("Which host?"))
        assertNull(f.runner.previewRewind(f.chat, first.id))
        assertNull(f.runner.rewind(f.chat, first.id))
        assertNull(f.runner.previewRewind(f.chat, "elsewhere"))
        assertNull(f.runner.rewind(f.chat, "elsewhere"))
        assertNull(f.runner.rewind(f.chat, "a2"))
        assertEquals(4, f.history().size)
        assertNull(f.state { true }.noticeNote)

        // While a run holds the chat, nothing edits its history; preview still answers.
        val held = Reply(ScriptedProvider.text("Done."), hold = CompletableDeferred())
        f.graph.replies(held)
        f.runner.send(f.chat, "use the usual host")
        held.asked.await()
        val before = f.history()
        assertNotNull(f.runner.previewRewind(f.chat, second.id))
        assertNull(f.runner.rewind(f.chat, second.id))
        assertFalse(f.runner.editSummary(f.chat, before.last().id, "A summary."))
        f.runner.summariseFrom(f.chat, second.id, null)
        f.runner.compactNow(f.chat)
        runCurrent()
        assertEquals(before, f.history())
        assertEquals(1, f.requests)
        assertNull(f.state { true }.summaryDraft)

        held.hold!!.complete(Unit)
        val done = f.state { !it.running }
        assertNull(done.errorNote)
        assertEquals(1, f.requests)
    }

    @Test
    fun `summarise from here fails with an error when the model writes no summary, and stores nothing`() = runTest {
        val f = fixture()
        f.graph.replies(ScriptedProvider.text("One."), ScriptedProvider.text("Two."), ScriptedProvider.text("Too short."))
        f.runner.send(f.chat, "first")
        f.state { !it.running && f.requests == 1 }
        f.runner.send(f.chat, "second")
        f.state { !it.running && f.requests == 2 }
        val stored = f.history()

        f.runner.summariseFrom(f.chat, stored[2].id, "keep it short")
        val failed = f.state { !it.running && it.errorNote != null }
        assertEquals(RunNote.SummariseFailed("the model returned no summary"), failed.errorNote)
        assertEquals("", failed.progress)
        assertNull(failed.progressNote)
        assertNull(failed.summaryDraft)
        assertEquals(3, f.requests)
        assertEquals(stored, f.history())
        // The ask: the chat as the next turn sends it, plus the question with where it starts and the instructions.
        val ask = f.graph.bodies().last()
        val context = modelContext(stored)
        val prompt = Compaction.fromPrompt(HelperPrompts.compaction(settings), context, 2, "keep it short")
        assertEquals(messagesOf(f.graph.bodies()[1]), messagesOf(ask).take(messagesOf(f.graph.bodies()[1]).size))
        assertTrue(prompt in textsOf(messagesOf(ask).last()), messagesOf(ask).last())
        // A reply with nothing after it has nothing to summarise: an error, and nothing is asked.
        f.runner.summariseFrom(f.chat, stored.last().id, null)
        val nothing = f.state { !it.running && it.errorNote != failed.errorNote }
        assertEquals(RunNote.SummariseFailed("there's nothing to summarise from that message (NOTHING_AFTER)"), nothing.errorNote)
        assertEquals(3, f.requests)
    }

    @Test
    fun `compact now asks with the chat's own request plus the summary prompt, and stores a checkpoint`() = runTest {
        val f = fixture()
        val summary = "## So far\nThe user planned a trip to the lakes; day 1 is set, day 2 is next."
        f.graph.replies(ScriptedProvider.text("Day 1: lakeside."), ScriptedProvider.text("Day 2: hills."), ScriptedProvider.text(summary))
        f.runner.send(f.chat, "plan a trip")
        f.state { !it.running && f.requests == 1 }
        f.runner.send(f.chat, "and day 2?")
        f.state { !it.running && f.requests == 2 }
        val stored = f.history()

        f.runner.compactNow(f.chat)
        val done = f.state { !it.running && it.noticeNote is RunNote.Compacted }
        assertEquals(RunNote.Compacted(4), done.noticeNote)
        assertEquals("", done.progress)
        assertNull(done.errorNote)
        assertEquals(stored, f.history().dropLast(1))
        val checkpoint = f.history().last().parts.single() as Part.Checkpoint
        assertEquals(summary, checkpoint.summary)
        assertEquals(4, checkpoint.replacedMessages)
        assertEquals(Role.USER, f.history().last().role)
        val lastTurn = messagesOf(f.graph.bodies()[1])
        val ask = messagesOf(f.graph.bodies()[2])
        assertEquals(lastTurn, ask.take(lastTurn.size))
        assertEquals(lastTurn.size + 2, ask.size)
        assertTrue(HelperPrompts.compaction(settings) in textsOf(ask.last()), ask.last())
        // Not a task: no receipt.
        assertEquals(2, f.graph.database.taskRunRows.size)
    }

    @Test
    fun `compact now that gets no summary is an error, and a short chat isn't summarised`() = runTest {
        val f = fixture()
        f.graph.replies(ScriptedProvider.text("Day 1: lakeside."))
        f.runner.send(f.chat, "plan a trip")
        f.state { !it.running && f.requests == 1 }
        // Two messages: too few to summarise; nothing is asked.
        f.runner.compactNow(f.chat)
        runCurrent()
        val idle = f.state { !it.running }
        assertNull(idle.errorNote)
        assertNull(idle.noticeNote)
        assertEquals(1, f.requests)

        f.graph.replies(ScriptedProvider.text("Day 2: hills."), ScriptedProvider.text(""))
        f.runner.send(f.chat, "and day 2?")
        f.state { !it.running && f.requests == 2 }
        f.runner.compactNow(f.chat)
        val failed = f.state { !it.running && it.errorNote != null }
        assertEquals(RunNote.CompactNowFailed("the model returned no summary"), failed.errorNote)
        assertEquals("", failed.progress)
        assertEquals(4, f.history().size)
    }

    @Test
    fun `a summary can only be edited while it's the chat's last message, and a blank one is never used`() = runTest {
        val f = fixture()
        f.user("plan a trip")
        f.reply("a1", Part.Text("Day 1: lakeside."))
        f.graph.conversations.append(Message("cp", f.chat, Role.USER, listOf(Part.Checkpoint("The user is planning a trip.", 2)), clock++))
        assertFalse(f.runner.editSummary(f.chat, "cp", "  "))
        assertFalse(f.runner.editSummary(f.chat, "a1", "Not a summary."))
        // No draft: Use summary does nothing.
        f.runner.useSummary(f.chat, "A summary that was never drafted.")
        runCurrent()
        assertEquals(3, f.history().size)

        assertTrue(f.runner.editSummary(f.chat, "cp", "  The user is planning a lakes trip.  "))
        val path = f.history()
        assertEquals(4, path.size)
        val edited = path.last().parts.single() as Part.Checkpoint
        assertEquals(Compaction.edited(path[2], "  The user is planning a lakes trip.  "), edited)
        assertEquals(RunNote.SummarySaved, f.state { true }.noticeNote)
        // The old one isn't the last message any more.
        assertFalse(f.runner.editSummary(f.chat, "cp", "Again."))
    }
}
