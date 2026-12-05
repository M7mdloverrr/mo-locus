package dev.locus.core.agent

import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.RememberedApproval
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Paths through the call gate ([AgentLoop]'s authorizeAndRun) and the step loop that other tests don't reach:
 * a background run refusing what its scope makes ask, a command rule held back for its folder, the remember
 * note, the site option after the reviewer's breaker, how a tool's failure reads, and stopping at a boundary.
 */
class AuthorizeAndRunTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private fun user(text: String) = Message("u", "c", Role.USER, listOf(Part.Text(text)), 0)

    private class Scripted(turns: List<AssistantTurn>, private val failure: Exception? = null) : ChatModel {
        private val queue = ArrayDeque(turns)
        val requests = mutableListOf<ChatRequest>()
        override val format = ApiFormat.OPENAI_CHAT
        override fun stream(request: ChatRequest): Flow<ChatEvent> = flow {
            requests += request
            failure?.let { throw it }
            emit(ChatEvent.Completed(queue.removeFirst()))
        }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        val audit = mutableListOf<AuditEntry>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) { audit += entry }
    }

    private class Gate(private val answer: ApprovalAnswer = ApprovalAnswer.DENY) : ApprovalGate {
        val asked = mutableListOf<ApprovalRequest>()
        override suspend fun request(request: ApprovalRequest) = answer(request).allowed
        override suspend fun answer(request: ApprovalRequest) = answer.also { asked += request }
    }

    private class Fake(
        private val name: String,
        override val risk: ToolRisk = ToolRisk.READ,
        private val indirect: String? = null,
        private val failure: Exception? = null,
    ) : Tool {
        var runs = 0
        override val spec = ToolSpec(
            name, name,
            ObjectSchema().string("url", "u", required = false).string("path", "p", required = false).string("command", "c", required = false).build(),
        )
        override fun describe(args: JsonObject) = name
        override suspend fun indirectTarget(args: JsonObject) = indirect
        override suspend fun execute(args: JsonObject): ToolResult {
            runs++
            failure?.let { throw it }
            return ToolResult("ok")
        }
    }

    /** Covers every call with [rule], or with nothing. */
    private class Memory(private val rule: RememberedApproval?) : ApprovalMemory {
        override suspend fun match(toolName: String, args: JsonObject) = rule
        override suspend fun remember(scope: ApprovalScope, forChat: Boolean) = Unit
    }

    private fun calls(vararg calls: Pair<String, String>) = AssistantTurn(
        "", calls.mapIndexed { i, (name, args) -> Part.ToolCall("k$i", name, args) }, StopReason.TOOL_USE, ApiFormat.OPENAI_CHAT, null,
    )

    private val done = AssistantTurn("done", emptyList(), StopReason.END_TURN, ApiFormat.OPENAI_CHAT, null)

    private suspend fun run(
        turns: List<AssistantTurn>,
        tools: List<Tool>,
        policy: ToolPolicy = ToolPolicy.ALLOW,
        gate: ApprovalGate = Gate(),
        config: AgentConfig = AgentConfig(),
        model: Scripted = Scripted(turns + done),
        ask: String = "go",
    ): Pair<Store, List<AgentEvent>> {
        val store = Store()
        var n = 0
        val events = AgentLoop(model, ToolRegistry(tools), { policy }, gate, store, config, ids = { "id${n++}" })
            .run(conversation, listOf(user(ask))).toList()
        return store to events
    }

    private fun List<AgentEvent>.outcome() = (last() as AgentEvent.Finished).outcome

    @Test
    fun `a background run refuses a call its scope would make ask`() = runTest {
        val tool = Fake("look")
        val (store, _) = run(listOf(calls("look" to "{}")), listOf(tool), config = AgentConfig(readOnly = true, escalate = { _, _ -> "The workflow asks here." }))
        assertEquals(0, tool.runs)
        assertEquals(ApprovalDecision.POLICY_DENIED, store.audit.single().decision)
        assertEquals(
            "Not allowed: The workflow asks here. This background run can't ask, so continue without it.",
            store.messages[1].toolResults.single().content,
        )
    }

    @Test
    fun `a command rule whose folder resolves elsewhere is held back and the user is asked`() = runTest {
        val tool = Fake("run_command", ToolRisk.WRITE, indirect = "app is a link to /elsewhere.")
        val gate = Gate()
        val rule = RememberedApproval("r", "run_command", ApprovalScopeKind.COMMAND, "npm test")
        val (store, _) = run(
            listOf(calls("run_command" to """{"command":"cd app && npm test"}""")), listOf(tool), ToolPolicy.ASK, gate,
            AgentConfig(approvals = Memory(rule)),
        )
        val asked = gate.asked.single()
        assertEquals(
            "run_command\nYou chose to always allow “npm test …”, but the folder it runs in isn't plainly inside the workspace: " +
                "app is a link to /elsewhere. So Al-Musaed asks.",
            asked.summary,
        )
        assertNull(asked.remember)
        assertNull(asked.rememberNote)
        assertEquals(0, tool.runs)
        assertEquals(ApprovalDecision.USER_DENIED, store.audit.single().decision)
    }

    @Test
    fun `a call that can't be remembered says why on its card`() = runTest {
        val gate = Gate()
        run(listOf(calls("run_command" to """{"command":"python3"}""")), listOf(Fake("run_command", ToolRisk.WRITE)), ToolPolicy.ASK, gate, AgentConfig(approvals = Memory(null)))
        val asked = gate.asked.single()
        assertNull(asked.remember)
        assertEquals("This command can't be remembered: python3 runs inline code or anything it is given.", asked.rememberNote)
    }

    @Test
    fun `once the reviewer's breaker trips, a card it would have blocked offers no site for the task`() = runTest {
        val gate = Gate(ApprovalAnswer.ALLOW)
        val reviewer = ToolReviewer { ReviewVerdict(Verdict.DENY, "not asked for") }
        val fetches = (1..4).map { i -> calls("fetch_url" to """{"url":"https://images.example.org/$i.png"}""") }
        val (store, _) = run(
            listOf(calls("read_file" to """{"path":"notes.md"}""")) + fetches, listOf(Fake("read_file"), Fake("fetch_url")), gate = gate,
            config = AgentConfig(reviewer = ReviewerSetup(reviewer, ReviewerMode.REVIEW_ALL_BUT_READS, trustedMessages = listOf("read notes.md"))),
        )
        assertEquals(
            listOf(ApprovalDecision.REVIEWER_DENIED, ApprovalDecision.REVIEWER_DENIED, ApprovalDecision.REVIEWER_DENIED, ApprovalDecision.USER_APPROVED),
            store.audit.filter { it.toolName == "fetch_url" }.map { it.decision },
        )
        val asked = gate.asked.single()
        assertEquals("Reviewer would block this: not asked for", asked.reviewerNote)
        assertNull(asked.siteForTask)
    }

    @Test
    fun `a tool's own failure is its result, and anything else it throws is named`() = runTest {
        val (store, _) = run(
            listOf(calls("a" to "{}", "b" to "{}")),
            listOf(Fake("a", failure = ToolException("disk full")), Fake("b", failure = IllegalStateException("boom"))),
        )
        val results = store.messages[1].toolResults
        assertEquals(listOf("disk full", "IllegalStateException: boom"), results.map { it.content })
        assertTrue(results.all { it.isError })
        assertEquals(listOf(ApprovalDecision.AUTO_ALLOWED, ApprovalDecision.AUTO_ALLOWED), store.audit.map { it.decision })
    }

    @Test
    fun `a stop at the step boundary ends the run before any request`() = runTest {
        val model = Scripted(listOf(done))
        val (store, events) = run(emptyList(), listOf(Fake("look")), model = model, config = AgentConfig(stopAtBoundary = { true }))
        assertEquals(listOf<AgentEvent>(AgentEvent.Finished(Outcome.Interrupted)), events)
        assertTrue(model.requests.isEmpty())
        assertTrue(store.messages.isEmpty())
    }

    @Test
    fun `a stop asked while the reply streamed answers every call without running it`() = runTest {
        var asks = 0
        val tool = Fake("look")
        val (store, events) = run(listOf(calls("look" to "{}", "look" to "{}")), listOf(tool), config = AgentConfig(stopAtBoundary = { asks++ > 0 }))
        assertEquals(0, tool.runs)
        assertEquals(listOf(Role.ASSISTANT, Role.TOOL), store.messages.map { it.role })
        assertEquals(
            List(2) { "Not run: the user took over this chat, so the run stopped here." },
            store.messages[1].toolResults.map { it.content },
        )
        assertTrue(store.audit.isEmpty())
        assertEquals(Outcome.Interrupted, events.outcome())
    }

    @Test
    fun `a request that fails is reported without a reply and ends the run`() = runTest {
        val sent = mutableListOf<String?>()
        val model = Scripted(emptyList(), failure = LlmException("bad request", 400, retryable = false))
        val (_, events) = run(emptyList(), listOf(Fake("look")), model = model, config = AgentConfig(onRequest = { _, replyId -> sent += replyId }))
        assertEquals(listOf<String?>(null), sent)
        val failed = events.outcome() as Outcome.Failed
        assertEquals("bad request", failed.message)
    }
}
