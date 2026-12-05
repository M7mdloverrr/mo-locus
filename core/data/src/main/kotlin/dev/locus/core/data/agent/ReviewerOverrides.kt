package dev.locus.core.data.agent

import dev.locus.core.agent.ChatPolicy
import dev.locus.core.agent.ChatScope
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolCallContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.Taint
import dev.locus.core.agent.UntrustedContent
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ProjectRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ReviewAudit
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * "Run anyway" on calls the safety reviewer blocked ([ReviewerBlock]): runs one for the user and keeps the ones
 * chosen while a chat's turn was going. [AgentRunner] decides when they run: now, starting a turn, when the chat is
 * idle; at the running task's next step boundary ([runQueued]); or when its turn ends first.
 */
internal class ReviewerOverrides(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val projects: ProjectRepository,
    /** [AgentRunner]'s change to a chat's [RunState]. */
    private val update: (conversationId: String, transform: (RunState) -> RunState) -> Unit,
) {
    /**
     * Blocked calls the user chose to run while that chat's turn was still going, oldest first. They run
     * at the next step boundary ([runQueued]), or when the turn ends if it ends first.
     */
    private val queued = ConcurrentHashMap<String, List<ReviewerBlock>>()

    /** Queues [block] behind the chat's earlier ones, until its turn's next step boundary or its end. */
    fun enqueue(conversationId: String, block: ReviewerBlock) {
        queued.merge(conversationId, listOf(block)) { older, newer -> older + newer }
    }

    /** Takes the chat's queued calls, oldest first, to run them now. */
    fun take(conversationId: String): List<ReviewerBlock> = queued.remove(conversationId).orEmpty()

    /** Forgets the chat's queued calls (the chat is being deleted). */
    fun drop(conversationId: String) {
        queued.remove(conversationId)
    }

    /** The run ended (cancelled) with calls still queued: their cards are offered again rather than run. */
    fun offerAgain(conversationId: String) {
        queued.remove(conversationId)?.let { left ->
            update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.map { b -> if (left.any { it.callId == b.callId }) b.copy(queued = false) else b }) }
        }
    }

    /**
     * Runs the calls the user chose to run anyway while the task worked, oldest first, as part of the
     * running step (the loop's [ToolCallContext] is current here). Returns their notes for the loop to
     * append. Cancelled part-way: results already in are stored, and calls not yet run go back to the
     * queue, so the turn's end offers them again.
     */
    suspend fun runQueued(conversationId: String): List<Message> {
        val overrides = take(conversationId)
        val ran = mutableListOf<Message>()
        overrides.forEachIndexed { i, block ->
            try {
                run(conversationId, block, midTask = true)?.let(ran::add)
            } catch (e: CancellationException) {
                queued.merge(conversationId, overrides.drop(i + 1)) { newer, older -> older + newer }
                withContext(NonCancellable) { ran.forEach { conversations.append(it) } }
                throw e
            }
        }
        return ran
    }

    /**
     * Runs a blocked call for the user and returns the message carrying its result, for the caller to
     * append; null when it couldn't run (the chat says why). Deny and the chat's own limits still apply
     * (they may have changed since). The original call was already answered with the block and history
     * is append-only, so the result reaches the agent as a hidden note: [midTask], a note of its own
     * inside the running task ([ModeNote.ranAnyway]); otherwise on a short user message that starts a
     * turn. Cancelled before the call finished, its card is offered again.
     */
    suspend fun run(conversationId: String, block: ReviewerBlock, midTask: Boolean): Message? {
        update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.filterNot { it.callId == block.callId }) }
        val call = prepare(conversationId, block) ?: return null
        val startedAt = System.currentTimeMillis()
        val result = execute(conversationId, block, call, midTask)
        record(conversationId, block, result, startedAt)
        return message(conversationId, block, result, midTask)
    }

    /** A blocked call as it would run now. */
    private class Prepared(val tool: Tool, val args: JsonObject, val conversation: Conversation?)

    /** The call's tool and arguments, checked against today's limits; null when it can't run (the chat says why). */
    private suspend fun prepare(conversationId: String, block: ReviewerBlock): Prepared? {
        val tool = tools.forChat(conversations.get(conversationId))[block.toolName]
        val args = runCatching { Json.parseToJsonElement(block.argumentsJson) as JsonObject }.getOrNull()
        if (tool == null || args == null) {
            update(conversationId) { it.withNotice(RunNote.ToolGone) }
            return null
        }
        val c = conversations.get(conversationId)
        val current = settings.current()
        val refusal = ChatPolicy.denial(tool, args, planMode = c?.planMode == true, disabled = c?.disabledTools.orEmpty(), temporary = c?.temporary == true)
            ?: ChatPolicy.projectDenial(tool, args, c?.projectId?.let { current.projectPolicies[it] })
            ?: "the tool is turned off in Settings → Permissions".takeIf { tools.policy(tool, current, c?.projectId) == ToolPolicy.DENY }
        if (refusal != null) update(conversationId) { it.copy(notice = "Couldn't run it: $refusal") }
        return Prepared(tool, args, c).takeIf { refusal == null }
    }

    /** Runs [call], showing its tool while it works; cancelled, the card is offered again. */
    private suspend fun execute(conversationId: String, block: ReviewerBlock, call: Prepared, midTask: Boolean): ToolResult {
        update(conversationId) { it.copy(activeTool = call.tool.spec.name) }
        // At a step boundary it runs as one of the step's calls: the run's context under its own call id
        // (its workspace changes go to this turn), with the project scope the loop set. Idle, as before,
        // in the chat's project.
        val callContext = if (midTask) coroutineContext[ToolCallContext]?.forCall(block.callId) else null
        val context = callContext ?: ChatScope.element(projects.scopeOf(call.conversation))
        return try {
            runCatchingCancellable { withContext(context) { call.tool.execute(call.args) } }.getOrElse(::failedResult)
        } catch (e: CancellationException) {
            update(conversationId) { st -> st.copy(reviewerBlocks = st.reviewerBlocks.filterNot { it.callId == block.callId } + block.copy(queued = false)) }
            throw e
        } finally {
            update(conversationId) { it.copy(activeTool = null) }
        }
    }

    /** The audit log's row for the override: the user's approval over the reviewer's deny. */
    private suspend fun record(conversationId: String, block: ReviewerBlock, result: ToolResult, startedAt: Long) {
        conversations.record(
            AuditEntry(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                callId = block.callId,
                toolName = block.toolName,
                argumentsJson = block.argumentsJson,
                decision = ApprovalDecision.USER_APPROVED,
                resultPreview = ReviewAudit(verdict = "deny", reason = block.reason, overridden = true).prefix(result.content.take(AUDIT_PREVIEW_CHARS)),
                isError = result.isError,
                startedAt = startedAt,
                finishedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** The message that carries [result] to the agent (see [run]). */
    private fun message(conversationId: String, block: ReviewerBlock, result: ToolResult, midTask: Boolean): Message {
        // Output from a tool that reads outside text is marked as such, so it taints the run (Taint.sourcesIn).
        val output = result.content.take(OVERRIDE_RESULT_CHARS).let { out ->
            if (Taint.isSource(block.toolName, out) && !UntrustedContent.isMarked(out)) {
                UntrustedContent.wrap(out, UntrustedContent.note("${block.toolName} output"))
            } else {
                out
            }
        }
        val note = "[From Al-Musaed, not typed by the user] The user overrode the safety reviewer and ran your blocked ${block.toolName} call " +
            "(${block.callId}) themselves, with the same arguments. " + (if (result.isError) "It failed:" else "Its result:") +
            "\n$output\nContinue the task from here."
        val head = if (midTask) Part.Text(ModeNote.wrap(ModeNote.ranAnyway(block.summary))) else Part.Text("Run anyway: ${block.summary}")
        return Message(UUID.randomUUID().toString(), conversationId, Role.USER, listOf(head, Part.Text(ModeNote.result(note))), System.currentTimeMillis())
    }

    private companion object {
        /** How much of the result the audit log keeps. */
        const val AUDIT_PREVIEW_CHARS = 500
    }
}

/** How much of a call's result reaches the agent, from Run anyway or an approved proposal. */
internal const val OVERRIDE_RESULT_CHARS = 20_000

/** A call that threw, as the result the agent reads; anything but an [Exception] (an Error) is not caught. */
private fun failedResult(e: Throwable): ToolResult = when (e) {
    is ToolException -> ToolResult.error(e.message.orEmpty())
    is Exception -> ToolResult.error("${e::class.simpleName}: ${e.message}")
    else -> throw e
}
