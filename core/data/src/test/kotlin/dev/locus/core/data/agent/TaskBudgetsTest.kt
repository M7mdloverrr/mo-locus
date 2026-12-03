package dev.locus.core.data.agent

import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.BudgetReached
import dev.locus.core.database.AuditEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TASK_BUDGET_ENTRY
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TaskOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A task's budget at the runner: the pause the chat shows and what Continue, Stop and Stop-while-paused do, the
 * Activity entries (each pause and the task's summary), a task with no budget, why a cost limit is off, and a
 * scheduled run that reaches its budget with nobody to ask. Pins the behaviour before the budgets move out of
 * AgentRunner (#359).
 */
class TaskBudgetsTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    /** A tool call that reports token use, so a 1-token budget is spent at the next step boundary. */
    private val spendingCall = ScriptedProvider.toolCall("call-1", "no_such_tool", "{}").removeSuffix("data: [DONE]\n\n") +
        "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}\n\ndata: [DONE]\n\n"

    private class Fixture(val graph: TestGraph, val chat: String) {
        val runner get() = graph.runner
        suspend fun state(until: (RunState) -> Boolean): RunState = runner.states.first { until(it[chat] ?: RunState()) }[chat] ?: RunState()
        val requests get() = graph.requests.count { it.url.host == "llm.test" }
        val entries: List<AuditEntity> get() = graph.database.auditRows.filter { it.conversationId == chat && it.toolName == TASK_BUDGET_ENTRY }
    }

    private fun TestGraph.replies(vararg bodies: String) {
        val queue = ArrayDeque(bodies.toList())
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: error("No scripted reply left")
                respond(next, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
    }

    private suspend fun TestScope.fixture(s: AppSettings, vararg replies: String): Fixture {
        val g = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))
        g.replies(*replies)
        val chat = g.conversations.create(s.defaultProviderId).id
        g.runner
        runCurrent()
        return Fixture(g, chat)
    }

    private val usedLine = Regex("""Used \d+ tokens · \d+s\.""")

    @Test
    fun `a task at its token limit pauses, Continue goes on, and Activity records the pause and the summary`() = runTest {
        val f = fixture(settings.copy(taskBudget = TaskBudget(tokens = 1)), spendingCall, ScriptedProvider.text("Done."))
        val id = assertNotNull(f.runner.sendFromApp(f.chat, "go", "[note]"))

        val paused = f.state { it.budgetPause != null }
        assertEquals(
            BudgetPause(
                BudgetLimit.TOKENS, "Paused: reached the 1-token budget for this task.",
                BudgetReached(BudgetLimit.TOKENS, paused = true, tokens = 1, costUsd = 0.0, minutes = 0),
            ),
            paused.budgetPause,
        )
        assertNull(paused.activeTool)
        assertEquals("", paused.progress)
        val meter = assertNotNull(paused.budget)
        assertEquals(1L, meter.tokenLimit)
        assertTrue(meter.tokens > 0)
        assertNull(meter.costUnavailable)
        assertEquals(1L, f.runner.taskBudgetTokens(f.chat))
        assertTrue(f.entries.isEmpty(), "nothing recorded before the user answers")

        f.runner.answerBudget(f.chat, continueTask = true)
        val run = assertNotNull(f.runner.awaitRun(id))
        assertEquals(TaskOutcome.DONE, run.outcome)
        assertEquals("Done.", run.answer)
        val done = f.state { !it.running }
        assertNull(done.budgetPause)
        // Continue added increments past what was spent; the meter stays on the finished chat.
        assertTrue(assertNotNull(done.budget).tokenLimit!! > 1)
        assertEquals(2, f.requests)
        assertNull(f.runner.taskBudgetTokens(f.chat))

        val (pause, summary) = f.entries.sortedBy { it.seq }.also { assertEquals(2, it.size) }
        assertEquals("USER_APPROVED", pause.decision)
        assertEquals("""{"event":"paused","limit":"tokens","tokens":1}""", pause.argumentsJson)
        assertTrue(pause.resultPreview.startsWith("Paused: reached the 1-token budget for this task. Used "), pause.resultPreview)
        assertTrue(pause.resultPreview.endsWith(" You chose Continue."), pause.resultPreview)
        assertTrue(pause.callId.startsWith("budget-"))
        assertEquals("AUTO_ALLOWED", summary.decision)
        assertEquals("""{"event":"summary","tokens":1}""", summary.argumentsJson)
        assertTrue(usedLine.matches(summary.resultPreview), summary.resultPreview)
        assertTrue(f.entries.none { it.isError })
    }

    @Test
    fun `Stop at a budget pause ends the task, recorded as denied`() = runTest {
        val f = fixture(settings.copy(taskBudget = TaskBudget(tokens = 1)), spendingCall, ScriptedProvider.text("never sent"))
        val id = assertNotNull(f.runner.sendFromApp(f.chat, "go", "[note]"))
        f.state { it.budgetPause != null }

        f.runner.answerBudget(f.chat, continueTask = false)
        val run = assertNotNull(f.runner.awaitRun(id))
        assertEquals(TaskOutcome.BUDGET, run.outcome)
        val done = f.state { !it.running }
        assertNull(done.budgetPause)
        assertEquals(1, f.requests)

        val (pause, summary) = f.entries.sortedBy { it.seq }.also { assertEquals(2, it.size) }
        assertEquals("USER_DENIED", pause.decision)
        assertTrue(pause.resultPreview.startsWith("Paused: reached the 1-token budget for this task. Used "), pause.resultPreview)
        assertTrue(pause.resultPreview.endsWith(" Stopped."), pause.resultPreview)
        assertEquals("AUTO_ALLOWED", summary.decision)
        // A late answer finds nothing waiting.
        f.runner.answerBudget(f.chat, continueTask = true)
        assertEquals(2, f.entries.size)
    }

    @Test
    fun `stopping the task while it's paused clears the pause and records only the summary`() = runTest {
        val f = fixture(settings.copy(taskBudget = TaskBudget(tokens = 1)), spendingCall, ScriptedProvider.text("never sent"))
        val id = assertNotNull(f.runner.sendFromApp(f.chat, "go", "[note]"))
        f.state { it.budgetPause != null }

        f.runner.cancel(f.chat)
        assertEquals(TaskOutcome.STOPPED, assertNotNull(f.runner.awaitRun(id)).outcome)
        val done = f.state { !it.running }
        assertNull(done.budgetPause)
        assertEquals(1, f.requests)
        val summary = f.entries.single()
        assertEquals("AUTO_ALLOWED", summary.decision)
        assertTrue(usedLine.matches(summary.resultPreview), summary.resultPreview)
        f.runner.answerBudget(f.chat, continueTask = true)
        assertEquals(1, f.entries.size)
    }

    @Test
    fun `a task with no budget shows none and records nothing`() = runTest {
        val f = fixture(settings, ScriptedProvider.text("Done."))
        val id = assertNotNull(f.runner.sendFromApp(f.chat, "go", "[note]"))
        assertEquals(TaskOutcome.DONE, assertNotNull(f.runner.awaitRun(id)).outcome)
        val done = f.state { !it.running }

        assertNull(done.budget)
        assertNull(done.budgetPause)
        assertNull(f.runner.taskBudgetTokens(f.chat))
        assertTrue(f.entries.isEmpty())
    }

    @Test
    fun `a cost limit without model prices says why it's off and never pauses`() = runTest {
        val f = fixture(settings.copy(taskBudget = TaskBudget(costUsd = 0.000001), modelCatalog = false), ScriptedProvider.text("Done."))
        val id = assertNotNull(f.runner.sendFromApp(f.chat, "go", "[note]"))
        val running = f.state { it.budget != null }
        val meter = assertNotNull(running.budget)
        assertEquals("Cost needs model prices: turn on model details (models.dev) in Settings → Models. Until then the cost limit is off.", meter.costUnavailable)
        assertNull(meter.costLimit)
        assertNull(meter.tokenLimit)
        assertNull(f.runner.taskBudgetTokens(f.chat))

        assertEquals(TaskOutcome.DONE, assertNotNull(f.runner.awaitRun(id)).outcome)
        f.state { !it.running }
        val summary = f.entries.single()
        assertEquals("""{"event":"summary","cost_usd":1.0E-6}""", summary.argumentsJson)
        assertTrue(usedLine.matches(summary.resultPreview), summary.resultPreview)
    }

    @Test
    fun `a cost limit on a model models_dev doesn't price names the model`() = runTest {
        val f = fixture(settings.copy(taskBudget = TaskBudget(costUsd = 0.000001), modelCatalog = true), ScriptedProvider.text("Done."))
        val id = assertNotNull(f.runner.sendFromApp(f.chat, "go", "[note]"))
        val meter = assertNotNull(f.state { it.budget != null }.budget)
        assertEquals("models.dev lists no price for test-model, so the cost limit is off.", meter.costUnavailable)
        assertNull(meter.costLimit)
        assertEquals(TaskOutcome.DONE, assertNotNull(f.runner.awaitRun(id)).outcome)
    }

    @Test
    fun `a scheduled run at its budget stops without asking and records only the summary`() = runTest {
        val f = fixture(settings.copy(taskBudget = TaskBudget(tokens = 1)), spendingCall, ScriptedProvider.text("never sent"))

        val run = f.runner.runInBackground(f.chat, "go")
        assertEquals(TaskOutcome.BUDGET, run.outcome)
        assertEquals(1, f.requests)
        val done = f.state { !it.running }
        assertNull(done.budgetPause)
        val summary = f.entries.single()
        assertEquals("AUTO_ALLOWED", summary.decision)
        assertEquals("""{"event":"summary","tokens":1}""", summary.argumentsJson)
    }
}
