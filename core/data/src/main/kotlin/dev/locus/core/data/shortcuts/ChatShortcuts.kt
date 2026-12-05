package dev.locus.core.data.shortcuts

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.R
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.data.lock.AppLock
import dev.locus.core.model.AppLockSettings
import dev.locus.core.model.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** One chat as a launcher and Direct Share shortcut. */
data class ChatShortcut(val id: String, val conversationId: String, val title: String, val pinned: Boolean, val rank: Int)

/**
 * Which chats become shortcuts (docs/design/android-bridge.md): pinned chats first, then the most
 * recent, at most [max]; never helpers, hidden chats or scheduled runs. Pure, so it is tested on the JVM.
 */
object ChatShortcutPlan {
    /** Most launchers show four shortcuts in an app's menu, and the static ones take three. */
    const val DEFAULT_MAX = 4

    const val PREFIX = "chat:"

    /** The share-target category in res/xml/shortcuts.xml (app). */
    const val SHARE_CATEGORY = "dev.locus.category.SHARE_TO_CHAT"

    fun idOf(conversationId: String) = PREFIX + conversationId

    /** The chat a shortcut id (from a share's EXTRA_SHORTCUT_ID) names, or null for any other id. */
    fun chatOf(shortcutId: String?): String? = shortcutId?.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.takeIf { it.isNotBlank() }

    /**
     * [lock]: with Lock Al-Musaed on there are no chat shortcuts (the launcher and the share sheet would show
     * chat titles to anyone holding the phone), and a locked chat is never one (docs/design/app-lock.md).
     * Imported archives are read-only: a shortcut or share target into one would have nowhere to type.
     */
    fun plan(chats: List<Conversation>, max: Int = DEFAULT_MAX, lock: AppLockSettings = AppLockSettings()): List<ChatShortcut> {
        if (max <= 0 || lock.enabled) return emptyList()
        val eligible = chats.filter { c ->
            !c.hidden && c.parentConversationId == null && !c.title.startsWith("Scheduled: ") && c.id !in lock.lockedChats &&
                !dev.locus.core.model.ImportedChats.isImported(c.id)
        }
        val (pinned, rest) = eligible.partition { it.pinned }
        return (pinned.sortedByDescending { it.updatedAt } + rest.sortedByDescending { it.updatedAt })
            .take(max)
            .mapIndexed { rank, c -> ChatShortcut(idOf(c.id), c.id, c.title.ifBlank { "Chat" }.take(MAX_LABEL), c.pinned, rank) }
    }

    /**
     * The chat a share's EXTRA_SHORTCUT_ID names, only when that chat is one of Al-Musaed's Direct Share
     * targets right now ([plan]); null otherwise. Any app can put any shortcut id on a share, and Android
     * doesn't say who sent it (the share sheet starts Al-Musaed on the sharing app's behalf), so an id is
     * trusted only as far as it names a target the share sheet could have offered: never a locked,
     * hidden, imported, helper or older chat, and nothing with Lock Al-Musaed on.
     */
    fun shareTarget(shortcutId: String?, plan: List<ChatShortcut>): String? =
        chatOf(shortcutId)?.takeIf { id -> plan.any { it.conversationId == id } }

    /** Ids published before and no longer in [now]: removed, long-lived copies included, so a deleted chat leaves no shortcut. */
    fun removed(before: Set<String>, now: List<ChatShortcut>): Set<String> = before.filter { it.startsWith(PREFIX) }.toSet() - now.map { it.id }.toSet()

    private const val MAX_LABEL = 40
}

/**
 * Keeps the launcher's chat shortcuts in step with the chat list: dynamic shortcuts for pinned and
 * recent chats, each also a Direct Share target (sharing to one lands in that chat), long-lived so the
 * share sheet can rank them. Started once from the app's startup.
 */
@Singleton
class ChatShortcuts @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val conversations: ConversationRepository,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val appLock: AppLock,
) {
    @Volatile private var published: Set<String> = emptySet()

    @OptIn(kotlinx.coroutines.FlowPreview::class)
    fun start() {
        scope.launch {
            val max = maxChats()
            // Waits for the lock's settings, so a locked chat is never published while they load.
            kotlinx.coroutines.flow.combine(conversations.all, appLock.status.filterNotNull()) { chats, lock -> ChatShortcutPlan.plan(chats, max, lock.settings) }
                .distinctUntilChanged()
                .debounce(1_000)
                .collect { plan ->
                    try {
                        publish(plan)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Rate-limited or refused by the launcher: the next change tries again.
                    }
                }
        }
    }

    /**
     * The chat a share to Al-Musaed lands in from Direct Share ([ChatShortcutPlan.shareTarget]): checked
     * against the plan as it stands now, not the last one published, so a share that starts Al-Musaed works
     * before the first publish.
     */
    suspend fun shareTarget(shortcutId: String?): String? {
        if (ChatShortcutPlan.chatOf(shortcutId) == null) return null
        val lock = appLock.status.filterNotNull().first().settings
        return ChatShortcutPlan.shareTarget(shortcutId, ChatShortcutPlan.plan(conversations.all.first(), maxChats(), lock))
    }

    private fun maxChats(): Int =
        runCatching { ShortcutManagerCompat.getMaxShortcutCountPerActivity(context) }.getOrDefault(ChatShortcutPlan.DEFAULT_MAX)
            .let { (it - STATIC_COUNT).coerceIn(0, ChatShortcutPlan.DEFAULT_MAX) }

    private fun publish(plan: List<ChatShortcut>) {
        val gone = ChatShortcutPlan.removed(published + ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }, plan)
        if (gone.isNotEmpty()) ShortcutManagerCompat.removeLongLivedShortcuts(context, gone.toList())
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val shortcuts = plan.map { s ->
            val intent = OpenChatLink.attach(context, Intent(launch).setAction(Intent.ACTION_VIEW).setFlags(0), s.conversationId)
            ShortcutInfoCompat.Builder(context, s.id)
                .setShortLabel(s.title)
                .setLongLabel(s.title)
                .setIcon(IconCompat.createWithResource(context, if (s.pinned) R.drawable.ic_shortcut_pinned_chat else R.drawable.ic_shortcut_chat))
                .setIntent(intent)
                .setRank(s.rank)
                .setLongLived(true)
                .setCategories(setOf(ChatShortcutPlan.SHARE_CATEGORY))
                .build()
        }
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
        published = plan.map { it.id }.toSet()
    }

    private companion object {
        /** New chat, Voice and Workspace (res/xml/shortcuts.xml). */
        const val STATIC_COUNT = 3
    }
}
