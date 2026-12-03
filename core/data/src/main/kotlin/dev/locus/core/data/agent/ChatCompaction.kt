package dev.locus.core.data.agent

import dev.locus.core.agent.ColdClearing
import dev.locus.core.agent.Compaction
import dev.locus.core.data.auth.ProviderAccess
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ModelDirectory
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.data.repository.UsageLog
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.HelperPrompts
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.model.UsageSource
import dev.locus.core.model.runCatchingCancellable
import dev.locus.core.ondevice.OnDeviceEngines
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import java.util.UUID

/** The chat's model as a summary asks it: opened as a turn opens it, its key and price, and what the summary used. */
internal class CompactionModels(
    private val access: ProviderAccess,
    private val onDevice: OnDeviceEngines,
    private val directory: ModelDirectory,
    private val usage: UsageLog,
) {
    suspend fun open(provider: ProviderConfig): ChatModel =
        if (provider.format == ApiFormat.ON_DEVICE) onDevice.chatModel(provider.model) else access.chatModel(provider)

    suspend fun missing(provider: ProviderConfig): String? = access.missing(provider)

    suspend fun price(provider: ProviderConfig) = directory.price(provider)

    suspend fun record(conversationId: String, provider: ProviderConfig, used: TokenUsage?, startedAt: Long) =
        usage.record(UsageSource.COMPACTION, conversationId, provider.id, provider.model, used, System.currentTimeMillis() - startedAt)
}

/**
 * Summaries of a chat (docs/design/compaction.md, docs/design/rewind.md): the checkpoint written before a turn or
 * when the user asks (Compact now), and Summarise from here's draft, which the user uses, edits or discards. The
 * chat's own model writes them, asked with the chat's own request so it reads the prompt cache. [slot] holds the
 * chat and changes its [RunState]; [draftOf] is the chat's [SummaryDraft] now.
 */
internal class ChatCompaction(
    private val conversations: ConversationRepository,
    private val settings: SettingsRepository,
    private val tools: ToolCatalog,
    private val models: CompactionModels,
    private val slot: ChatSlot,
    private val draftOf: (String) -> SummaryDraft?,
) {
    /** Compact now's run: summarises the chat so far into a checkpoint, and says so if it failed. */
    suspend fun compactNow(conversationId: String) {
        runCatching { compact(conversationId) }.onFailure { e ->
            if (e is CancellationException) throw e
            slot.update(conversationId) { it.withProgress(null).withError(RunNote.CompactNowFailed(e.message)) }
        }
    }

    /**
     * The summary written before a turn when the chat is near its model's window. A failure doesn't stop
     * the turn (it may still fit), but the user is told: otherwise the next request could overflow with
     * a provider error that doesn't say why. Anything that isn't an [Exception] isn't caught.
     */
    suspend fun compactBeforeTurn(conversationId: String) {
        runCatchingCancellable { compact(conversationId) }.onFailure { e ->
            if (e !is Exception) throw e
            slot.update(conversationId) { it.withProgress(null).withNotice(RunNote.CompactionFailed(e.message)) }
        }
    }

    suspend fun needsCompaction(conversationId: String): Boolean {
        val conversation = conversations.get(conversationId) ?: return false
        val provider = settings.current().provider(conversation.providerId)?.let { chatProvider(it, conversation) }
        val setup = provider?.let { compactionSetup(it, settings.current(), models.price(it)) }
        val used = setup?.let { conversations.history(conversationId).lastOrNull { m -> m.usage != null }?.usage }
        return if (setup == null || used == null) false else Compaction.due(used, setup)
    }

    /**
     * Writes a checkpoint: the chat's own model summarises everything so far, asked with the same
     * system prompt, tools and history as a normal turn so the request is a prompt-cache hit.
     */
    private suspend fun compact(conversationId: String) {
        val conversation = conversations.get(conversationId) ?: return
        val current = settings.current()
        val provider = current.provider(conversation.providerId)?.let { chatProvider(it, conversation) }
        val history = provider?.let { modelContext(conversations.history(conversationId)) }
        if (provider == null || history == null || history.size < MIN_HISTORY) return
        slot.update(conversationId) { it.withProgress(RunNote.Summarising) }
        val model = models.open(provider)
        val startedAt = System.currentTimeMillis()
        val chatTools = tools.forChat(conversation)
        val clearing = ColdClearing.policyFor(model.format, current.clearColdToolResults)
        val turn = model.stream(compactionRequest(conversation, history, chatTools.specs, current, clearing = clearing).copy(deferredTools = chatTools.requestDeferred()))
            .filterIsInstance<ChatEvent.Completed>().first().turn
        models.record(conversationId, provider, turn.usage, startedAt)
        val summary = turn.text.trim()
        if (summary.length < Compaction.MIN_SUMMARY_CHARS) error("the model returned no summary")
        conversations.append(
            Message(UUID.randomUUID().toString(), conversationId, Role.USER, listOf(Compaction.checkpoint(summary, history, provider.contextWindow)), System.currentTimeMillis()),
        )
        slot.update(conversationId) { it.withProgress(null).withNotice(RunNote.Compacted(history.size)) }
    }

    /** Summarise from here's run ([AgentRunner.summariseFrom]): the draft, or the error that stopped it. */
    suspend fun summariseFrom(conversationId: String, messageId: String, instructions: String?) {
        runCatchingCancellable { draftSummary(conversationId, messageId, instructions) }.onFailure { e ->
            if (e !is Exception) throw e
            slot.update(conversationId) { it.withProgress(null).withError(RunNote.SummariseFailed(e.message)) }
        }
    }

    private suspend fun draftSummary(conversationId: String, messageId: String, instructions: String?) {
        val conversation = conversations.get(conversationId) ?: return
        val current = settings.current()
        val base = current.provider(conversation.providerId) ?: error(RunNote.NoProvider.english)
        val provider = chatProvider(base, conversation)
        models.missing(provider)?.let { error(it) }
        val context = modelContext(conversations.history(conversationId))
        val from = Compaction.from(context, messageId)
        from.unavailable?.let { error("there's nothing to summarise from that message ($it)") }
        if (Compaction.serverCompactedIn(context.drop(from.start))) {
            error("the provider already compacted that part of the chat on its server")
        }
        slot.update(conversationId) { it.withProgress(RunNote.SummarisingFrom) }
        val model = models.open(provider)
        val startedAt = System.currentTimeMillis()
        val chatTools = tools.forChat(conversation)
        val clearing = ColdClearing.policyFor(model.format, current.clearColdToolResults)
        val prompt = Compaction.fromPrompt(HelperPrompts.compaction(current), context, from.start, instructions)
        val request = compactionRequest(conversation, context, chatTools.specs, current, clearing = clearing, prompt = prompt).copy(deferredTools = chatTools.requestDeferred())
        val turn = model.stream(request).filterIsInstance<ChatEvent.Completed>().first().turn
        models.record(conversationId, provider, turn.usage, startedAt)
        val summary = turn.text.trim()
        if (summary.length < Compaction.MIN_SUMMARY_CHARS) error("the model returned no summary")
        val checkpoint = Compaction.checkpointFrom(summary, context, from.start, provider.contextWindow, clearing = clearing)
        val leaf = conversations.activeLeaf(conversationId)
        slot.update(conversationId) { it.withProgress(null).copy(summaryDraft = SummaryDraft(messageId, leaf, checkpoint)) }
    }

    /**
     * Stores the draft summary with [text] as the user left it: a checkpoint appended at the end of the chat
     * (history stays append-only). Not used when the chat moved on since it was written, or while a run goes.
     */
    fun useSummary(conversationId: String, text: String) {
        val draft = draftOf(conversationId) ?: return
        if (text.isBlank()) return
        slot.hold(conversationId) {
            if (conversations.activeLeaf(conversationId) != draft.leaf) {
                slot.update(conversationId) { it.copy(summaryDraft = null).withError(RunNote.SummaryStale) }
                return@hold
            }
            conversations.append(Message(UUID.randomUUID().toString(), conversationId, Role.USER, listOf(draft.checkpoint.copy(summary = text.trim())), System.currentTimeMillis()))
            slot.update(conversationId) { it.copy(summaryDraft = null, error = null, errorNote = null).withNotice(RunNote.SummarySaved) }
        }
    }

    /** Throws the draft summary away (its tokens are spent; nothing was stored). */
    fun discardSummary(conversationId: String) = slot.update(conversationId) { it.copy(summaryDraft = null) }

    /**
     * Saves [text] as the summary of the checkpoint [checkpointId], which must be the chat's last message (the
     * model hasn't read it yet): a new checkpoint that supersedes it is appended; the old one stays stored.
     * False when it isn't the last message any more, or a run holds the chat.
     */
    suspend fun editSummary(conversationId: String, checkpointId: String, text: String): Boolean {
        if (text.isBlank()) return false
        return slot.hold(conversationId) {
            val path = conversations.history(conversationId)
            val last = path.lastOrNull()?.takeIf { it.id == checkpointId && it.parts.any { p -> p is Part.Checkpoint } } ?: return@hold false
            val edited = Compaction.edited(last, text)
            conversations.append(Message(UUID.randomUUID().toString(), conversationId, Role.USER, listOf(edited), System.currentTimeMillis()))
            slot.update(conversationId) { it.withNotice(RunNote.SummarySaved) }
            true
        }?.await() == true
    }

    private companion object {
        /** Fewer messages than this in the model's context aren't worth a summary. */
        const val MIN_HISTORY = 4
    }
}
