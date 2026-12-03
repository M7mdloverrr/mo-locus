package dev.locus.core.data.needsyou

import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ProposalDraft
import dev.locus.core.agent.ProposalReceipt
import dev.locus.core.agent.Proposals
import dev.locus.core.data.agent.ProposalApproval
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How Approve in Needs you ends when the call doesn't simply run (docs/design/needs-you.md): the tool fails, the
 * checks now ask for something the card didn't show, or the chat has a run going. Each outcome's status, stored
 * outcome and the note the agent reads are pinned before the proposal code moves out of AgentRunner (#359);
 * ProposalApprovalTest covers recording, a plain approval, races, declines, expiry and a tool turned off.
 */
class ProposalApprovalOutcomesTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val args = """{"path":"notes/plan.md","content":"Buy milk"}"""

    /** A memory note: a call that persists what the run read, so outside content makes it ask (Taint). */
    private val memory = """{"topic":"shopping","summary":"Buy milk","content":"Buy milk"}"""

    private class Fixture(val graph: TestGraph, val chat: String, val id: String) {
        val runner get() = graph.runner
        suspend fun proposal(): Proposal = graph.proposals.get(id)!!
        suspend fun lastNote() = graph.conversations.history(chat).last()
        fun approvedAudits(tool: String = "write_file") = graph.database.auditRows.count { it.toolName == tool && it.decision == ApprovalDecision.USER_APPROVED.name }
    }

    /** A call (a write by default) proposed in a fresh chat, as a scheduled run would record it, with [flags] shown on its card. */
    private suspend fun TestScope.proposed(
        tool: String = "write_file",
        callArgs: String = args,
        flags: Set<ApprovalFlag> = emptySet(),
        taintSources: Set<String> = emptySet(),
    ): Fixture {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val draft = ProposalDraft(chat, "call-1", tool, callArgs, "Write notes/plan.md", null, flags, taintSources, null)
        val receipt = g.proposals.record(ProposalOrigin("t", "Morning plan"), draft) as ProposalReceipt.Recorded
        return Fixture(g, chat, receipt.id)
    }

    private fun texts(m: dev.locus.core.model.Message) = m.parts.filterIsInstance<Part.Text>().map { it.text }

    @Test
    fun `a call that fails is reported as failed, in Needs you and to the agent`() = runTest {
        val f = proposed()
        // A folder where the file would go: the write fails.
        f.graph.workspace.resolve("notes/plan.md").mkdirs()

        val result = f.runner.approveProposal(f.id)
        assertTrue(result is ProposalApproval.Failed, result.toString())
        assertTrue(result.message.isNotBlank())
        assertEquals(ProposalStatus.FAILED, f.proposal().status)
        assertEquals(result.message.take(500), f.proposal().outcome)
        assertEquals(1, f.approvedAudits())

        val note = f.lastNote()
        assertEquals(Role.USER, note.role)
        assertTrue(ModeNote.isAgentNote(note))
        assertEquals("Write notes/plan.md", ModeNote.proposalApproved(note))
        assertEquals(ModeNote.result(Proposals.approvedNote("write_file", "call-1", failed = true, output = result.message)), texts(note).last())
        assertNull(f.runner.states.first()[f.chat]?.activeTool)
    }

    @Test
    fun `a call that now needs a confirmation the card didn't show is blocked, and the agent is told why`() = runTest {
        // The run had read outside content, but the card asked for nothing more than the call itself.
        val f = proposed("memory_save", memory, taintSources = setOf("fetch_url"))

        val result = f.runner.approveProposal(f.id)
        val why = "Since it was proposed, it also needs a confirmation for something the card didn't show (" +
            ApprovalFlag.TAINTED.label + "). Ask for it again in a chat."
        assertEquals(ProposalApproval.Blocked(why), result)
        assertFalse(f.graph.home.memoryDir.walk().any { it.isFile && "Buy milk" in it.readText() })
        assertEquals(ProposalStatus.FAILED, f.proposal().status)
        assertEquals(why, f.proposal().outcome)
        assertEquals(0, f.approvedAudits("memory_save"))
        val note = f.lastNote()
        assertEquals("Write notes/plan.md", ModeNote.proposalApproved(note))
        assertEquals(ModeNote.result(Proposals.blockedNote("memory_save", "call-1", why)), texts(note).last())
    }

    @Test
    fun `the same call, with the confirmation shown on its card, runs`() = runTest {
        val f = proposed("memory_save", memory, flags = setOf(ApprovalFlag.TAINTED), taintSources = setOf("fetch_url"))
        assertEquals(ProposalApproval.Ran, f.runner.approveProposal(f.id))
        assertEquals(1, f.approvedAudits("memory_save"))
        assertTrue(f.graph.home.memoryDir.walk().any { it.isFile && "Buy milk" in it.readText() })
        assertEquals(ProposalStatus.DONE, f.proposal().status)
        assertEquals(ModeNote.result(Proposals.approvedNote("memory_save", "call-1", failed = false, output = f.proposal().outcome.orEmpty())), texts(f.lastNote()).last())
    }

    @Test
    fun `while its chat has a run going it is busy and stays waiting`() = runTest {
        val f = proposed()
        val hold = CompletableDeferred<Unit>()
        val asked = CompletableDeferred<Unit>()
        f.graph.http = { request ->
            if (request.url.host == "llm.test") {
                asked.complete(Unit)
                hold.await()
                respond(ScriptedProvider.text("Done."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        f.runner.send(f.chat, "hello")
        asked.await()

        assertEquals(ProposalApproval.Busy, f.runner.approveProposal(f.id))
        assertEquals(ProposalStatus.PENDING, f.proposal().status)
        assertFalse(f.graph.workspace.resolve("notes/plan.md").exists())

        hold.complete(Unit)
        f.runner.states.first { it[f.chat]?.running == false }
        // Its chat idle again (the run shows idle only once its slot is free), it can be approved.
        assertEquals(ProposalApproval.Ran, f.runner.approveProposal(f.id))
    }
}
