package dev.locus

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ApplicationProvider
import dev.locus.core.data.agent.OpenChatLink
import dev.locus.core.data.lock.AppLock
import dev.locus.core.data.shortcuts.ChatShortcuts
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What MainActivity does with an intent it's started or resumed with: a notification's chat, then a
 * share, then a launch action, each handled once, and nothing during setup.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AppIntentsTest {
    @get:Rule
    val main = MainDispatcherRule()

    private val host = ViewModelHost()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun TestScope.share(): ShareViewModel {
        val g = TestGraph(backgroundScope, dispatcher = StandardTestDispatcher(testScheduler))
        val lock = AppLock.forTest(g.settingsRepository, device = { false }, scope = backgroundScope)
        val shortcuts = ChatShortcuts(context, g.conversations, backgroundScope, lock)
        return host.add(ShareViewModel(context, g.conversations, g.settingsRepository, g.workspaceRepository, shortcuts))
    }

    /** Runs [block] with a fresh ShareViewModel, cleared afterwards. */
    private fun withShare(block: suspend TestScope.(ShareViewModel) -> Unit) = runTest {
        try {
            block(share())
        } finally {
            host.clear()
        }
    }

    private fun stack(vararg keys: NavKey) = mutableStateListOf(*keys)

    @Test
    fun `a notification opens its chat, once`() = withShare { share ->
        val backStack = stack(ConversationsRoute)
        val intent = OpenChatLink.attach(context, Intent(Intent.ACTION_MAIN), "a")
        AppIntents.handle(intent, backStack, context, share) {}
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), backStack.toList())
        // The link and the action are gone, so recreation or a second delivery opens nothing.
        assertNull(OpenChatLink.chatId(context, intent))
        assertNull(intent.action)
        AppIntents.handle(intent, backStack, context, share) {}
        assertEquals(listOf(ConversationsRoute, ChatRoute("a")), backStack.toList())
    }

    @Test
    fun `another app's intent naming a chat opens nothing`() = withShare { share ->
        val backStack = stack(ConversationsRoute)
        val intent = Intent(Intent.ACTION_MAIN).putExtra(OpenChatLink.EXTRA_CHAT, "a")
        AppIntents.handle(intent, backStack, context, share) {}
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack.toList())
        assertNull(intent.getStringExtra(OpenChatLink.EXTRA_CHAT))
    }

    @Test
    fun `the notification's chat opens before the launch action's screen`() = withShare { share ->
        val backStack = stack(ConversationsRoute)
        val intent = OpenChatLink.attach(context, Intent(LaunchActions.WORKSPACE), "a")
        AppIntents.handle(intent, backStack, context, share) {}
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), WorkspaceRoute()), backStack.toList())
        assertNull(intent.action)
    }

    @Test
    fun `launch actions open their screens`() = withShare { share ->
        var focused = 0
        val backStack = stack(ConversationsRoute, ChatRoute("a"), WorkspaceRoute())
        // The tile and the assist gesture: home, with the ask bar focused.
        AppIntents.handle(Intent(LaunchActions.ASK), backStack, context, share) { focused++ }
        assertEquals(listOf<NavKey>(ConversationsRoute), backStack.toList())
        AppIntents.handle(Intent(Intent.ACTION_ASSIST), stack(ConversationsRoute, TerminalRoute), context, share) { focused++ }
        assertEquals(2, focused)
        // The usage widget and the update notification.
        AppIntents.handle(Intent(LaunchActions.INSIGHTS), backStack, context, share) { focused++ }
        AppIntents.handle(Intent(LaunchActions.UPDATES), backStack, context, share) { focused++ }
        assertEquals(listOf(ConversationsRoute, AnalyticsRoute, SettingsRoute(dev.locus.core.model.SettingsDestination.About)), backStack.toList())
        // An action that isn't Locus's opens nothing.
        AppIntents.handle(Intent("dev.locus.action.SOMETHING_ELSE"), backStack, context, share) { focused++ }
        assertEquals(3, backStack.size)
        assertEquals(2, focused)
    }

    @Test
    fun `a share opens a new chat with the shared text as its draft`() = withShare { share ->
        val backStack = stack(ConversationsRoute)
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "look at this")
        AppIntents.handle(intent, backStack, context, share) {}
        // The chat is created in the background; it opens once it exists.
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (backStack.size < 2) delay(10) } }
        val chat = backStack.last() as ChatRoute
        assertEquals("look at this", chat.draft)
        assertNull(intent.action)
    }

    @Test
    fun `the new chat and voice shortcuts open a new chat`() = withShare { share ->
        val backStack = stack(ConversationsRoute)
        AppIntents.handle(Intent(LaunchActions.NEW_CHAT), backStack, context, share) {}
        AppIntents.handle(Intent(LaunchActions.VOICE), backStack, context, share) {}
        withContext(Dispatchers.Default) { withTimeout(10_000) { while (backStack.size < 3) delay(10) } }
        val opened = backStack.drop(1).map { it as ChatRoute }
        assertEquals(setOf(false, true), opened.map { it.voice }.toSet())
        assertTrue(opened.all { it.draft == null })
    }

    @Test
    fun `nothing opens during setup, then the intent is handled`() = withShare { share ->
        val backStack = stack(OnboardingRoute)
        val intent = OpenChatLink.attach(context, Intent(LaunchActions.WORKSPACE), "a")
        val job = launch { AppIntents.handle(intent, backStack, context, share) {} }
        runCurrent()
        assertEquals(listOf<NavKey>(OnboardingRoute), backStack.toList())
        assertEquals(LaunchActions.WORKSPACE, intent.action)
        // Setup finishes: home replaces it.
        ScreenMoves.finishSetup(backStack, chatId = null)
        Snapshot.sendApplyNotifications()
        runCurrent()
        job.join()
        assertEquals(listOf(ConversationsRoute, ChatRoute("a"), WorkspaceRoute()), backStack.toList())
    }
}
