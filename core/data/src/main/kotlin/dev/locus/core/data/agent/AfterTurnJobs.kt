package dev.locus.core.data.agent

import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.repository.LibraryRepository
import dev.locus.core.data.repository.SettingsRepository
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Conversation
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The side jobs after a finished turn: the chat's title and follow-up suggestions ([titles]), and after a longer
 * task the lesson-saving [reflection]. They aren't urgent: while the phone is hot or in battery saver they wait
 * ([deferred]). What they show goes through [slot]'s run state.
 */
internal class AfterTurnJobs(
    private val scope: CoroutineScope,
    private val deferred: DeferredWork,
    private val titles: TitleAndSuggestions,
    private val reflection: ReflectionPass,
    private val library: LibraryRepository,
    private val slot: ChatSlot,
) {
    /**
     * Starts the side jobs of [conversation]'s turn that just completed on [provider], with [settings] as the turn
     * read them and [toolsUsed] tools run. Only for a completed turn the user watches (not read-only, not a comparison).
     */
    fun schedule(conversation: Conversation, provider: ProviderConfig, settings: AppSettings, toolsUsed: Int) {
        scope.launch { deferred.runOrHold("${conversation.id}/after", conversation.id) { titles.run(conversation.id, provider) } }

        // Reflection: after a longer task, one short extra call over the same transcript (a prompt-cache
        // hit) may save lessons to memory. It runs after the chat is marked done, so it never holds the
        // chat busy, and its turn isn't kept in the chat, so the transcript stays exactly what the user saw.
        // Never in a temporary chat: it saves nothing to memory (docs/design/temporary-chats.md). Nor while every memory
        // write asks (docs/design/memory-approval.md): nobody is there to approve its saves, so the request would be wasted.
        // The pass checks the chat and the settings again when it runs: they may have changed during the task (#341).
        if (toolsUsed >= REFLECT_AFTER_TOOLS && provider.format != ApiFormat.ON_DEVICE && ReflectionPass.reflects(conversation, settings)) {
            scope.launch { deferred.runOrHold("${conversation.id}/reflect", conversation.id) { reflect(conversation.id, provider) } }
        }
    }

    /** The after-task reflection of [conversationId]; lessons it saved show in the chat. */
    private suspend fun reflect(conversationId: String, provider: ProviderConfig) {
        val saved = reflection.run(conversationId, provider)
        if (saved > 0) {
            library.refresh()
            slot.update(conversationId) { it.withNotice(RunNote.LessonsSaved(saved)) }
        }
    }

    private companion object {
        const val REFLECT_AFTER_TOOLS = 6
    }
}

/**
 * Side jobs after a finished turn, on the helper model: a real title after the first exchange (or after
 * the first real request, when the chat opened with small talk; see [HelperModel.shouldTitle]), and
 * follow-up suggestions, shown only while [isRunning] says no other turn started.
 */
internal class TitleAndSuggestions(
    private val settings: SettingsRepository,
    private val conversations: ConversationRepository,
    private val helper: HelperModel,
    private val slot: ChatSlot,
    private val isRunning: (String) -> Boolean,
) {
    suspend fun run(conversationId: String, provider: ProviderConfig) {
        val s = settings.current()
        val history = conversations.history(conversationId)
        // What the user wrote, oldest first; a message with only attachments counts as a request.
        val userTexts = history.filter { it.role == Role.USER && !ModeNote.isAgentNote(it) && it.parts.none { p -> p is Part.Checkpoint } }
            .map { it.userText.ifBlank { "(attachment)" } }
        val title = conversations.get(conversationId)?.title
        if (s.autoTitle && s.telegramRemote.chatId != conversationId && HelperModel.shouldTitle(userTexts, title)) {
            helper.complete(
                provider, HelperModel.titlePrompt(HelperModel.excerpt(history, turns = 4, perMessage = 500), s), maxOutputTokens = 60,
                source = dev.locus.core.model.UsageSource.TITLE, conversationId = conversationId, quick = true,
            )
                ?.let(HelperModel::cleanTitle)
                // Only if the title is still the one checked: a name the user gave meanwhile stays (#341).
                ?.let { conversations.renameIf(conversationId, expected = title, title = it) }
        }
        if (s.suggestFollowUps) {
            val ideas = helper.complete(
                provider, HelperModel.suggestionsPrompt(HelperModel.excerpt(history, turns = 6, perMessage = 600), s), maxOutputTokens = 200,
                source = dev.locus.core.model.UsageSource.SUGGESTIONS, conversationId = conversationId, quick = true,
            )
                ?.let(HelperModel::cleanSuggestions).orEmpty()
            // Only if the user hasn't started another turn meanwhile.
            if (ideas.isNotEmpty() && !isRunning(conversationId)) slot.update(conversationId) { it.copy(suggestions = ideas) }
        }
    }
}
