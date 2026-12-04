package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.AttemptUsage
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.LlmFailure
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ReplyInfo
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Paths through [AgentLoop]'s step loop that other tests don't reach: whose model a helper's reply names,
 * a failure without a message, an overflow with too little to summarise, a tool that ends the turn, a budget
 * stop with nobody to ask, declined attempts billed, and a summary at the threshold that failed being tried again.
 */
class StepLoopTest {
    private val conversation = Conversation("c", "t", "chat-provider", "system", 0, 0, modelOverride = "chat-model")
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)

    /** Plays [script] in order: a turn, or an exception to throw for that request. */
    private class Scripted(vararg script: Any) : ChatModel {
        private val queue = ArrayDeque(script.toList())
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request.copy(messages = request.messages.toList())
            when (val next = queue.removeFirst()) {
                is Throwable -> throw next
                is AssistantTurn -> emit(ChatEvent.Completed(next))
                else -> error("bad script")
            }
        }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private class Fake(private val name: String, override val endsTurn: Boolean = false, private val failure: Exception? = null) : Tool {
        var runs = 0
        override val risk = ToolRisk.READ
        override val spec = ToolSpec(name, name, ObjectSchema().build())
        override fun describe(args: JsonObject) = name
        override suspend fun execute(args: JsonObject): ToolResult {
            runs++
            failure?.let { throw it }
            return ToolResult("ok")
        }
    }

    private fun calls(name: String, id: String = "k", usage: TokenUsage? = null) =
        AssistantTurn("", listOf(Part.ToolCall(id, name, "{}")), StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null, usage = usage)

    private val done = AssistantTurn("done", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)
    private val summary = AssistantTurn("Looked twice; nothing else is left to do in this task at all.", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)

    private fun run(model: ChatModel, tools: List<Tool>, config: AgentConfig, store: Store = Store()): Flow<AgentEvent> {
        var n = 0
        return AgentLoop(model, ToolRegistry(tools), { ToolPolicy.ALLOW }, { true }, store, config, ids = { "id${n++}" }, clock = { 0 })
            .run(conversation, listOf(user))
    }

    private fun List<AgentEvent>.outcome() = filterIsInstance<AgentEvent.Finished>().single().outcome

    @Test
    fun `a helper's reply names its own model, and the model the provider fell back to`() = runTest {
        val model = Scripted(done.copy(servedModel = "other-model"))
        val store = Store()
        run(model, emptyList(), AgentConfig(providerId = "helper-provider", model = "helper-model"), store).toList()
        assertEquals(ReplyInfo("helper-provider", "other-model", 0, 0, "helper-model"), store.messages.single().reply)
    }

    @Test
    fun `a chat's reply names the chat's model when the run sets none`() = runTest {
        val store = Store()
        run(Scripted(done), emptyList(), AgentConfig(), store).toList()
        assertEquals(ReplyInfo("chat-provider", "chat-model", 0, 0, null), store.messages.single().reply)
    }

    @Test
    fun `a failure without a message is named by its type`() = runTest {
        val events = run(Scripted(IllegalStateException()), emptyList(), AgentConfig()).toList()
        val failed = assertIs<Outcome.Failed>(events.outcome())
        assertEquals("java.lang.IllegalStateException", failed.message)
        assertEquals(null, failed.overflow)
    }

    @Test
    fun `an overflow with too little to summarise fails at once, not as one after summarising`() = runTest {
        val model = Scripted(LlmException("p: prompt is too long: 1200 tokens > 1000 maximum", 400, kind = LlmFailure.CONTEXT_OVERFLOW))
        val events = run(model, emptyList(), AgentConfig(compaction = CompactionSetup(1_000, prompt = "Summarise the chat."))).toList()
        assertEquals(AgentEvent.CompactionFailed("too little to summarise"), events.filterIsInstance<AgentEvent.CompactionFailed>().single())
        assertTrue(events.none { it is AgentEvent.Compacting })
        val failed = assertIs<Outcome.Failed>(events.outcome())
        assertTrue("no longer fits" in failed.message && "even after" !in failed.message, failed.message)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a tool that ends the turn stops the run after its result, unless it failed`() = runTest {
        val plan = Fake("propose_plan", endsTurn = true)
        val model = Scripted(calls("propose_plan"), done)
        val store = Store()
        val events = run(model, listOf(plan), AgentConfig(), store).toList()
        assertEquals(Outcome.Completed, events.outcome())
        assertEquals(1, model.requests.size)
        assertEquals(listOf(Role.ASSISTANT, Role.TOOL), store.messages.map { it.role })

        val failing = Scripted(calls("propose_plan"), done)
        val after = run(failing, listOf(Fake("propose_plan", endsTurn = true, failure = ToolException("no plan"))), AgentConfig()).toList()
        assertEquals(Outcome.Completed, after.outcome())
        assertEquals(2, failing.requests.size)
    }

    @Test
    fun `a budget reached with nobody to ask stops between steps, and a helper gets no wrap-up note`() = runTest {
        for (config in listOf(AgentConfig(), AgentConfig(depth = 1, budgetWrapUp = "Wrap up now."), AgentConfig(budgetWrapUp = " "))) {
            val budget = RunBudget(TaskBudget(tokens = 1_000))
            val tool = Fake("look")
            val model = Scripted(calls("look", usage = TokenUsage(2_000, 0)), done)
            val store = Store()
            val events = run(model, listOf(tool), config.copyWith(budget), store).toList()
            val stopped = assertIs<Outcome.BudgetStopped>(events.outcome())
            assertEquals(BudgetLimit.TOKENS, stopped.limit)
            assertEquals(1, model.requests.size)
            assertEquals(1, tool.runs)
            assertEquals(listOf(Role.ASSISTANT, Role.TOOL), store.messages.map { it.role })
        }
    }

    private fun AgentConfig.copyWith(budget: RunBudget) = AgentConfig(depth = depth, budgetWrapUp = budgetWrapUp, budget = budget)

    @Test
    fun `attempts the provider declined are billed at their own model, after the reply's`() = runTest {
        val priced = mutableListOf<String?>()
        val budget = RunBudget(TaskBudget(tokens = 1_000_000), price = { _, m -> priced += m; null })
        val turn = done.copy(
            usage = TokenUsage(100, 10),
            servedModel = "fallback",
            declinedAttempts = listOf(AttemptUsage("first", TokenUsage(50, 0)), AttemptUsage("second", TokenUsage(20, 0))),
        )
        run(Scripted(turn), emptyList(), AgentConfig(budget = budget)).toList()
        assertEquals(listOf<String?>("fallback", "first", "second"), priced)
        assertEquals(180, budget.meter().tokens)
    }

    @Test
    fun `a summary at the threshold that failed is tried again at the next step`() = runTest {
        val bad = LlmException("summary refused", 400, retryable = false)
        val model = Scripted(calls("look", "k1", TokenUsage(900, 50)), bad, calls("look", "k2", TokenUsage(900, 50)), summary, done)
        val events = run(model, listOf(Fake("look")), AgentConfig(compaction = CompactionSetup(1_000, prompt = "Summarise the chat."))).toList()
        assertEquals(Outcome.Completed, events.outcome())
        assertEquals(listOf("summary refused"), events.filterIsInstance<AgentEvent.CompactionFailed>().map { it.reason })
        assertEquals(1, events.count { it is AgentEvent.Compacted })
        assertEquals(5, model.requests.size)
    }

    @Test
    fun `without reported usage nothing is summarised at the threshold`() = runTest {
        val model = Scripted(calls("look"), done)
        val events = run(model, listOf(Fake("look")), AgentConfig(compaction = CompactionSetup(1_000, prompt = "Summarise the chat."))).toList()
        assertEquals(Outcome.Completed, events.outcome())
        assertTrue(events.none { it is AgentEvent.Compacting || it is AgentEvent.CompactionFailed })
        assertEquals(2, model.requests.size)
    }
}
