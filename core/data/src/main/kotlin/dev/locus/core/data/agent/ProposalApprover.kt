package dev.locus.core.data.agent

import dev.locus.core.agent.AgentConfig
import dev.locus.core.agent.AgentLoop
import dev.locus.core.agent.ApprovalFlag
import dev.locus.core.agent.ApprovalGate
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovedCall
import dev.locus.core.agent.ChatPolicy
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.Proposals
import dev.locus.core.agent.SkillManifests
import dev.locus.core.agent.ToolRegistry
import dev.locus.core.agent.workflow.WorkflowPlan
import dev.locus.core.agent.workflow.WorkflowRender
import dev.locus.core.agent.workflow.WorkflowScope
import dev.locus.core.data.needsyou.Proposal
import dev.locus.core.data.needsyou.ProposalRepository
import dev.locus.core.data.needsyou.ProposalStatus
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatScopeSpec
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/** What running a proposal needs of [AgentRunner]'s chats: holding a chat's slot, and changing its [RunState]. */
internal interface ChatSlot {
    /** Runs [block] holding the chat's slot without showing a run; null when a run holds it. */
    fun <T> hold(conversationId: String, block: suspend () -> T): Deferred<T>?

    fun update(conversationId: String, transform: (RunState) -> RunState)
}

/**
 * Approve in Needs you (docs/design/needs-you.md): runs a proposal once, exactly as proposed, through the same
 * checks as a call in a chat with today's settings, and adds how it went to the run's chat as a note the agent
 * reads next time.
 */
internal class ProposalApprover(
    private val proposals: ProposalRepository,
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val projects: ProjectRepository,
    private val library: LibraryRepository,
) {
    /** Approves proposal [id], holding its chat while it runs ([slot]), so it never lands in the middle of a turn. */
    suspend fun approve(id: String, slot: ChatSlot): ProposalApproval {
        val p = proposals.get(id) ?: return ProposalApproval.Gone
        return unapprovable(p) ?: slot.hold(p.conversationId) { run(p, slot) }?.await() ?: ProposalApproval.Busy
    }

    private fun unapprovable(p: Proposal): ProposalApproval? = when {
        p.expired(proposals.now()) -> ProposalApproval.Expired
        p.status != ProposalStatus.PENDING -> ProposalApproval.Gone
        else -> null
    }

    private suspend fun run(p: Proposal, slot: ChatSlot): ProposalApproval {
        // The claim decides: of two taps (or a tap racing an expiry) exactly one gets past it.
        if (!proposals.claim(p.id)) {
            return if (proposals.get(p.id)?.expired(proposals.now()) == true) ProposalApproval.Expired else ProposalApproval.Gone
        }
        val attempt = try {
            runCatchingCancellable { attempt(p, slot) }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { proposals.finish(p.id, ran = false, outcome = "Stopped before it finished.") }
            throw e
        }
        return attempt.getOrElse { e -> failed(p, e) }
    }

    /** It threw (an [Exception]; anything else is not caught): failed, and its chat isn't told. */
    private suspend fun failed(p: Proposal, e: Throwable): ProposalApproval {
        if (e !is Exception) throw e
        val why = "${e::class.simpleName}: ${e.message}"
        proposals.finish(p.id, ran = false, outcome = why)
        return ProposalApproval.Failed(why)
    }

    /** The chat a proposal runs in, as it is now. */
    private data class ProposedCall(
        val conversation: Conversation,
        val current: AppSettings,
        val registry: ToolRegistry,
        val scope: ChatScopeSpec?,
        val history: List<Message>,
        val workflowPlan: WorkflowPlan? = WorkflowRender.active(history),
    )

    private suspend fun attempt(p: Proposal, slot: ChatSlot): ProposalApproval {
        val conversation = conversations.get(p.conversationId)
        if (conversation == null) {
            proposals.finish(p.id, ran = false, outcome = CHAT_DELETED)
            return ProposalApproval.Blocked(CHAT_DELETED)
        }
        val call = ProposedCall(conversation, settings.current(), tools.forChat(conversation), projects.scopeOf(conversation), conversations.history(p.conversationId))
        // A path that now leads into a folder connected from the phone's storage (the user's own files) was never
        // proposable; it isn't run from a proposal either, whatever the card said.
        return if (writesConnected(p, call)) blocked(p, CONNECTED_FOLDER) else runApproved(p, call, slot)
    }

    private suspend fun writesConnected(p: Proposal, call: ProposedCall): Boolean {
        val target = call.registry[p.toolName]
        val callArgs = runCatching { Json.parseToJsonElement(p.argumentsJson) as JsonObject }.getOrNull()
        return target != null && callArgs != null && withContext(ChatScope.element(call.scope)) { target.asksFirst(callArgs) }
    }

    private suspend fun runApproved(p: Proposal, call: ProposedCall, slot: ChatSlot): ProposalApproval {
        val gate = ProposedCallGate(p)
        val loop = loop(p, call, gate)
        slot.update(p.conversationId) { it.copy(activeTool = p.toolName) }
        val ran = try {
            loop.runApproved(p.conversationId, Part.ToolCall(p.callId, p.toolName, p.argumentsJson), call.history, p.taintSources)
        } finally {
            slot.update(p.conversationId) { it.copy(activeTool = null) }
        }
        return settle(p, ran, gate.refusal)
    }

    /** A loop that runs only the approved call, with the chat's limits read when it runs. */
    private fun loop(p: Proposal, call: ProposedCall, gate: ApprovalGate) = AgentLoop(
        model = NoModel,
        tools = call.registry,
        policyFor = { tool -> tools.policy(tool, call.current, call.conversation.projectId) },
        gate = gate,
        store = conversations,
        config = AgentConfig(
            restrict = { tool, args ->
                val c = conversations.get(p.conversationId)
                ChatPolicy.denial(tool, args, planMode = c?.planMode == true, disabled = c?.disabledTools.orEmpty(), temporary = c?.temporary == true)
                    ?: ChatPolicy.projectDenial(tool, args, c?.projectId?.let { settings.current().projectPolicies[it] })
            },
            // Always asks, so the user's Approve is what lets it run (recorded as approved by the user), and a
            // workflow's own approval points still apply.
            escalate = { tool, args ->
                call.workflowPlan?.let { plan -> WorkflowScope.escalation(plan, tool, args) } ?: PROPOSAL_ESCALATION
            },
            trustedHosts = { tools.userHosts(settings.current()) + tools.addressBarHosts(p.conversationId) },
            skillManifests = SkillManifests { library.skillManifest(it) },
            scope = call.scope,
            spill = tools.outputSpill,
            // The project's block rules apply to an approved proposal too (docs/design/rules.md).
            rules = call.scope?.let { ProjectRuleRunner(it.projectId, settings::current, tools.linux) },
        ),
        ids = { UUID.randomUUID().toString() },
    )

    /** Records how the call went and tells its chat. */
    private suspend fun settle(p: Proposal, ran: ApprovedCall, refusal: String?): ProposalApproval {
        val output = ran.content.take(OVERRIDE_RESULT_CHARS)
        if (!ran.ran) return blocked(p, refusal ?: output)
        proposals.finish(p.id, ran = !ran.isError, outcome = output)
        tell(p, Proposals.approvedNote(p.toolName, p.callId, ran.isError, output))
        return if (ran.isError) ProposalApproval.Failed(output) else ProposalApproval.Ran
    }

    /** Al-Musaed's checks stopped it ([why], as the model reads it): it didn't run, and its chat is told. */
    private suspend fun blocked(p: Proposal, why: String): ProposalApproval.Blocked {
        proposals.finish(p.id, ran = false, outcome = why)
        tell(p, Proposals.blockedNote(p.toolName, p.callId, why))
        return ProposalApproval.Blocked(why)
    }

    /** Adds [note] to the proposal's chat for the agent, under the card's summary (append-only). */
    private suspend fun tell(p: Proposal, note: String) {
        conversations.append(
            Message(
                UUID.randomUUID().toString(), p.conversationId, Role.USER,
                listOf(Part.Text(ModeNote.wrap(ModeNote.proposalApproved(p.summary))), Part.Text(ModeNote.result(note))),
                System.currentTimeMillis(),
            ),
        )
    }

    /**
     * The user's tap on Approve, for this call only: the request the checks build must be the proposed call,
     * asking for nothing the card didn't show. Nothing can be remembered (no ApprovalMemory). [refusal] says why
     * it refused.
     */
    private class ProposedCallGate(private val p: Proposal) : ApprovalGate {
        var refusal: String? = null
            private set

        override suspend fun request(request: ApprovalRequest): Boolean {
            val shown = p.flags - ApprovalFlag.ESCALATED
            val asked = (request.flags ?: ApprovalFlag.entries.toSet()) - ApprovalFlag.ESCALATED
            val more = asked - shown
            refusal = when {
                request.toolName != p.toolName || request.argumentsJson != p.argumentsJson -> "It isn't the call that was proposed."
                more.isNotEmpty() -> "Since it was proposed, it also needs a confirmation for something the card didn't show (" +
                    more.sorted().joinToString { it.label } + "). Ask for it again in a chat."
                else -> return true
            }
            return false
        }
    }

    private companion object {
        /** The line that makes a proposal ask when it's approved, so the user's tap is what runs it. */
        const val PROPOSAL_ESCALATION = "Proposed by a scheduled or triggered run; the user approved it in Needs you."
        const val CHAT_DELETED = "Its chat was deleted."
        const val CONNECTED_FOLDER = "It now writes to a folder connected from the phone's storage, which a proposal can't. Ask for it in a chat."
    }
}
