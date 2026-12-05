package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.startsTurn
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
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * "Run anyway" on a call the safety reviewer blocked, at the runner (no view model): what the chat says when a
 * limit refuses it, the note the agent reads after it ran or failed, its audit row, dismissing the card, and a
 * call queued while the turn's last reply was streaming. Pins the behaviour before the override code moves out
 * of AgentRunner (#359); RunAnywayTest in feature/chat covers the step boundary and Stop.
 */
class RunAnywayOverrideTest {
    private val reviewed = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        reviewerMode = ReviewerMode.REVIEW_ASKS,
        // Set to Ask, so the reviewer's deny blocks it (an allowed call would only be passed on to the user).
        toolPolicies = mapOf("write_file" to ToolPolicy.ASK),
    )

    private class Reply(val body: String, val hold: CompletableDeferred<Unit>? = null) {
        val asked = CompletableDeferred<Unit>()
    }

    private fun OutgoingContent.text() = (this as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()

    private fun isReview(body: String) = "safety reviewer for an AI agent" in body

    /** Chat requests get [replies] in order; the reviewer denies everything it's asked. */
    private fun TestGraph.replies(vararg replies: Reply) {
        val queue = ArrayDeque(replies.toList())
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else if (isReview(request.body.text())) {
                respond(ScriptedProvider.text("""{"verdict":"deny","reason":"not part of the task"}"""), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: error("No scripted reply left")
                next.asked.complete(Unit)
                next.hold?.await()
                respond(next.body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
    }

    /** The chat requests' bodies (not the reviewer's), oldest first. */
    private fun TestGraph.bodies(): List<String> =
        requests.filter { it.url.host == "llm.test" }.map { it.body.text() }.filterNot(::isReview)

    private class Fixture(val graph: TestGraph, val chat: String) {
        val runner get() = graph.runner
        suspend fun state(until: (RunState) -> Boolean): RunState = runner.states.first { until(it[chat] ?: RunState()) }[chat] ?: RunState()
        suspend fun history() = graph.conversations.history(chat)
        suspend fun roles() = history().map { it.role }
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, reviewed, dispatcher = StandardTestDispatcher(testScheduler))
        val chat = g.conversations.create(reviewed.defaultProviderId).id
        return Fixture(g, chat)
    }

    private fun writePlan() = ScriptedProvider.toolCall("c1", "write_file", """{"path":"plan.md","content":"step one\n"}""")

    /** Sends a task whose write the reviewer blocks, and waits until it ended with the card offered. */
    private suspend fun Fixture.blockedAndIdle(vararg after: Reply): RunState {
        graph.replies(Reply(writePlan()), Reply(ScriptedProvider.text("I couldn't write the plan.")), *after)
        runner.send(chat, "write a plan")
        return state { !it.running && it.reviewerBlocks.isNotEmpty() && it.streamingText.isEmpty() }
    }

    private fun Message.texts() = parts.filterIsInstance<Part.Text>().map { it.text }

    @Test
    fun `run anyway when idle stores the result as a note on a short user message, with an overridden audit row`() = runTest {
        val f = fixture()
        val blocked = f.blockedAndIdle(Reply(ScriptedProvider.text("Thanks, the plan is written.")))
        val block = blocked.reviewerBlocks.single()
        assertEquals("c1", block.callId)
        assertFalse(block.queued)

        f.runner.runAnyway(f.chat, "c1")
        val done = f.state { !it.running && it.reviewerBlocks.isEmpty() && f.graph.bodies().size == 3 }
        assertNull(done.activeTool)
        assertEquals("step one\n", f.graph.workspace.resolve("plan.md").readText())
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER, Role.ASSISTANT), f.roles())

        val ran = f.history()[4]
        assertTrue(ran.startsTurn())
        val (head, note) = ran.texts()
        assertEquals("Run anyway: ${block.summary}", head)
        val audit = f.graph.conversations.observeAudit().first().single { it.callId == "c1" && it.decision == ApprovalDecision.USER_APPROVED }
        assertEquals("write_file", audit.toolName)
        assertEquals(block.argumentsJson, audit.argumentsJson)
        assertFalse(audit.isError)
        val (record, output) = ReviewAudit.split(audit.resultPreview)
        assertEquals(ReviewAudit(verdict = "deny", reason = block.reason, overridden = true), record)
        assertEquals(
            ModeNote.result(
                "[From Al-Musaed, not typed by the user] The user overrode the safety reviewer and ran your blocked write_file call " +
                    "(c1) themselves, with the same arguments. Its result:\n$output\nContinue the task from here.",
            ),
            note,
        )
        assertTrue("overrode the safety reviewer" in f.graph.bodies().last())
    }

    @Test
    fun `a call that fails still reaches the agent, as failed, and starts the turn`() = runTest {
        val f = fixture()
        // A folder where the file would go: the write fails.
        f.graph.workspace.resolve("plan.md").mkdirs()
        val blocked = f.blockedAndIdle(Reply(ScriptedProvider.text("The write failed.")))

        f.runner.runAnyway(f.chat, blocked.reviewerBlocks.single().callId)
        f.state { !it.running && it.reviewerBlocks.isEmpty() && f.graph.bodies().size == 3 }
        assertTrue(f.graph.workspace.resolve("plan.md").isDirectory)
        val audit = f.graph.conversations.observeAudit().first().single { it.callId == "c1" && it.decision == ApprovalDecision.USER_APPROVED }
        assertTrue(audit.isError)
        val note = f.history()[4].texts().last()
        assertTrue("themselves, with the same arguments. It failed:\n" in note, note)
        assertTrue("It failed:" in f.graph.bodies().last())
    }

    @Test
    fun `a tool turned off in Settings since is refused, the card goes, and no turn starts`() = runTest {
        val f = fixture()
        f.blockedAndIdle()
        val asked = f.graph.bodies().size
        f.graph.settingsRepository.setToolPolicy("write_file", ToolPolicy.DENY)

        f.runner.runAnyway(f.chat, "c1")
        val refused = f.state { it.notice != null }
        runCurrent()
        assertEquals("Couldn't run it: the tool is turned off in Settings → Permissions", refused.notice)
        assertTrue(refused.reviewerBlocks.isEmpty())
        assertFalse(f.graph.workspace.resolve("plan.md").exists())
        assertEquals(asked, f.graph.bodies().size)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), f.roles())
        assertTrue(f.graph.conversations.observeAudit().first().none { it.decision == ApprovalDecision.USER_APPROVED })
    }

    @Test
    fun `a dismissed card is gone and can't be run any more`() = runTest {
        val f = fixture()
        f.blockedAndIdle()
        f.runner.dismissReviewerBlock(f.chat, "c1")
        assertTrue(f.state { true }.reviewerBlocks.isEmpty())

        f.runner.runAnyway(f.chat, "c1")
        runCurrent()
        assertFalse(f.state { true }.running)
        assertFalse(f.graph.workspace.resolve("plan.md").exists())
        assertEquals(4, f.history().size)
    }

    @Test
    fun `run anyway while the last reply streams runs it after the turn, as a new turn`() = runTest {
        val f = fixture()
        val last = Reply(ScriptedProvider.text("I couldn't write the plan."), hold = CompletableDeferred())
        f.graph.replies(Reply(writePlan()), last, Reply(ScriptedProvider.text("Thanks, the plan is written.")))
        f.runner.send(f.chat, "write a plan")
        last.asked.await()
        f.state { it.reviewerBlocks.isNotEmpty() }

        f.runner.runAnyway(f.chat, "c1")
        val queued = f.state { it.reviewerBlocks.singleOrNull()?.queued == true }
        assertTrue(queued.running)
        assertFalse(f.graph.workspace.resolve("plan.md").exists())

        last.hold!!.complete(Unit)
        val done = f.state { !it.running && it.reviewerBlocks.isEmpty() && f.graph.bodies().size == 3 }
        assertNull(done.activeTool)
        assertEquals("step one\n", f.graph.workspace.resolve("plan.md").readText())
        // The turn had ended (no step boundary left): it ran as the idle case does, on a message that starts a turn.
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER, Role.ASSISTANT), f.roles())
        val ran = f.history()[4]
        assertTrue(ran.startsTurn())
        assertTrue(ran.texts().first().startsWith("Run anyway: "))
        assertTrue("overrode the safety reviewer" in f.graph.bodies().last())
    }
}
