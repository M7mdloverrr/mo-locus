package dev.locus.core.data.agent

import dev.locus.core.agent.Rewind
import dev.locus.core.agent.recoverTranscript
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.ToolCatalog
import dev.locus.core.model.Message
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Role
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Rewind here (docs/design/rewind.md) and the notes it and Undo leave for a chat's agent: what a rewind would do,
 * doing it while holding the chat ([slot]), and telling the agent before its next request. [folderOf] is a chat's
 * project folder ("" outside projects), to show paths as its agent sees them; asked only when a note is pending.
 */
internal class ChatRewind(
    private val conversations: ConversationRepository,
    private val tools: ToolCatalog,
    /** Change tracking, for Rewind here's files. */
    private val changes: ChangeRepository,
    private val slot: ChatSlot,
    private val folderOf: suspend (String) -> String,
) {
    /**
     * Paths the user undid from a chat's changes card that its agent hasn't been told about yet. They
     * reach it as a note: at the next step boundary while it works, or on the user's next message.
     * Kept in memory: after a restart the agent reads every file again before changing it anyway.
     */
    private val undoNotes = ConcurrentHashMap<String, List<String>>()

    /** The user undid changes to [paths] in [conversationId]: the agent is told before its next request. */
    fun noteUndo(conversationId: String, paths: List<String>) {
        if (paths.isEmpty()) return
        undoNotes.merge(conversationId, paths) { old, new -> (old + new).distinct() }
    }

    /** A rewind the chat's agent hasn't been told about yet: files put back, files left, actions that stay. */
    private data class RewindNote(val restored: List<String>, val notRestored: List<String>, val effects: List<String>) {
        operator fun plus(other: RewindNote) = RewindNote(
            (restored + other.restored).distinct(), (notRestored + other.notRestored).distinct(), (effects + other.effects).distinct(),
        )
    }

    /** Rewinds ([rewind]) the agent hasn't been told about, by chat; delivered like [undoNotes]. */
    private val rewindNotes = ConcurrentHashMap<String, RewindNote>()

    /**
     * The notes for the agent's next request: a rewind first (what it no longer sees), then files undone from a
     * changes card. One string, so it rides on the next message or step boundary as the undo note always did.
     */
    suspend fun takeUndoNote(conversationId: String): String? {
        val rewind = rewindNotes.remove(conversationId)
        val undo = undoNotes.remove(conversationId)
        if (rewind == null && undo == null) return null
        // Undo records paths from the workspace root; a project chat's agent knows them from its folder, which is
        // looked up here (not taken from a run) since the note often goes out before the turn's run starts.
        val prefix = folderOf(conversationId).takeIf { it.isNotEmpty() }?.let { "$it/" }
        fun shown(paths: List<String>) = if (prefix == null) paths else paths.map { it.removePrefix(prefix) }
        val rewound = rewind?.let { ModeNote.rewound(shown(it.restored), shown(it.notRestored), it.effects) }
        val undone = undo?.let { ModeNote.userUndid(shown(it)) }
        return listOfNotNull(rewound, undone).joinToString(" ")
    }

    /** What Rewind here from [messageId] would do (nothing is changed): null when it isn't offered there ([Rewind.plan]). */
    suspend fun preview(conversationId: String, messageId: String): RewindPreview? {
        val path = conversations.history(conversationId)
        val cut = Rewind.plan(path, messageId).cut ?: return null
        return RewindPreview(
            messageId = messageId,
            userMessage = path.first { it.id == messageId }.role == Role.USER,
            files = changes.rewindPlan(conversationId, cut.laterTurns),
            effects = effectsAfter(conversationId, cut.later),
            draft = cut.draft,
        )
    }

    private suspend fun effectsAfter(conversationId: String, later: List<Message>): List<Rewind.Effect> {
        val registry = tools.forChat(conversations.get(conversationId))
        return Rewind.effects(later) { name -> registry[name]?.risk }
    }

    /**
     * Rewinds the chat to [messageId]: the workspace files the later turns changed go back (newest first, a file
     * changed since is left as it is), the chat continues from there as a new branch (the old continuation stays
     * in the tree), and the agent is told before its next request. Holds the chat's slot meanwhile. Null when it
     * isn't offered there or a run holds the chat.
     */
    suspend fun rewind(conversationId: String, messageId: String): RewindResult? = slot.hold(conversationId) {
        val path = conversations.history(conversationId)
        val cut = Rewind.plan(path, messageId).cut ?: return@hold null
        val outcome = changes.rewind(conversationId, cut.laterTurns)
        val effects = effectsAfter(conversationId, cut.later)
        conversations.setActiveLeaf(conversationId, cut.leaf)
        // Back to a point mid-call (a turn cut off there): its calls get their "not run" results, as a branch switch does.
        val recovery = recoverTranscript(conversations.history(conversationId))
        if (recovery.missingResults.isNotEmpty()) {
            conversations.append(Message(UUID.randomUUID().toString(), conversationId, Role.TOOL, recovery.missingResults, System.currentTimeMillis()))
        }
        val note = RewindNote(outcome.restored.sorted(), outcome.skipped.map { it.path }.sorted(), effects.map { it.note })
        rewindNotes.merge(conversationId, note) { old, new -> old + new }
        slot.update(conversationId) {
            it.copy(
                error = null, errorNote = null, failure = null, suggestions = emptyList(), reviewerBlocks = emptyList(),
                interrupted = recovery.unfinished, summaryDraft = null,
            ).withNotice(RunNote.Rewound(outcome.restored.size, outcome.skipped.size))
        }
        RewindResult(outcome, cut.draft)
    }?.await()
}
