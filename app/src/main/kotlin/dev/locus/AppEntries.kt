package dev.locus

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.res.stringResource
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavKey
import dev.locus.core.data.lock.AppLock
import dev.locus.core.ui.ChatLockGate
import dev.locus.core.ui.providerName
import dev.locus.feature.activity.ActivityRoute as ActivityScreen
import dev.locus.feature.analytics.AnalyticsRoute as AnalyticsScreen
import dev.locus.feature.browser.BrowserRoute as BrowserScreen
import dev.locus.feature.chat.ChatRoute as ChatScreen
import dev.locus.feature.chat.ConversationsRoute as ConversationsScreen
import dev.locus.feature.chat.ProjectEditorRoute as ProjectEditorScreen
import dev.locus.feature.chat.ProjectRoute as ProjectScreen
import dev.locus.feature.chat.ProjectsRoute as ProjectsScreen
import dev.locus.feature.library.LibraryRoute as LibraryScreen
import dev.locus.feature.onboarding.OnboardingRoute as OnboardingScreen
import dev.locus.feature.onboarding.PersonaRoute as PersonaScreen
import dev.locus.feature.settings.SettingsRoute as SettingsScreen
import dev.locus.feature.settings.ondevice.OnDeviceModelScreen
import dev.locus.feature.settings.ondevice.OnDeviceModelsScreen
import dev.locus.feature.settings.ondevice.OnDeviceSearchScreen
import dev.locus.feature.tasks.TasksRoute as TasksScreen
import dev.locus.feature.workspace.WorkspaceRoute as WorkspaceScreen
import dev.locus.feature.workspace.linux.health.LinuxHealthRoute as LinuxHealthScreen
import dev.locus.feature.workspace.linux.health.LinuxPackagesRoute as LinuxPackagesScreen
import dev.locus.feature.workspace.terminal.TerminalRoute as TerminalScreen

/*
 * MainActivity's screens, one function per area, each registering its routes with LocusNavigation's
 * NavDisplay. A screen opens another by adding its route to [backStack]; [pop] is back.
 */

/** Home; [askFocus] is read inside the screen, so a tile tap recomposes home alone. */
internal fun EntryProviderScope<NavKey>.homeEntry(backStack: MutableList<NavKey>, askFocus: () -> Int) {
    entry<ConversationsRoute> {
        ConversationsScreen(
            onOpenConversation = { backStack.add(ChatRoute(it)) },
            onOpenSettings = { backStack.add(SettingsRoute()) },
            onOpenWorkspace = { backStack.add(WorkspaceRoute()) },
            onOpenWorkspaceFile = { path -> backStack.add(WorkspaceRoute(openPath = path)) },
            onOpenActivity = { backStack.add(ActivityRoute()) },
            onOpenLibrary = { backStack.add(LibraryRoute()) },
            onOpenTasks = { backStack.add(TasksRoute) },
            onOpenAnalytics = { backStack.add(AnalyticsRoute) },
            onOpenMessage = { id, messageId -> backStack.add(ChatRoute(id, focusMessageId = messageId)) },
            onOpenProjects = { backStack.add(ProjectsRoute) },
            onOpenProject = { backStack.add(ProjectRoute(it)) },
            onNewProject = { backStack.add(ProjectEditRoute()) },
            onOpenAgentIdentity = { backStack.add(PersonaRoute) },
            askFocusKey = askFocus(),
        )
    }
}

/** Projects, one project, its editor and its rules (docs/design/projects.md). */
internal fun EntryProviderScope<NavKey>.projectEntries(backStack: MutableList<NavKey>, pop: () -> Unit) {
    entry<ProjectsRoute> {
        ProjectsScreen(
            onBack = pop,
            onOpenProject = { backStack.add(ProjectRoute(it)) },
            onNewProject = { backStack.add(ProjectEditRoute()) },
        )
    }
    entry<ProjectRoute> { key ->
        ProjectScreen(
            projectId = key.projectId,
            onBack = pop,
            onOpenChat = { backStack.add(ChatRoute(it)) },
            onEdit = { backStack.add(ProjectEditRoute(key.projectId)) },
        )
    }
    entry<ProjectEditRoute> { key ->
        ProjectEditorScreen(
            projectId = key.projectId,
            onBack = pop,
            onSaved = { id -> ScreenMoves.projectSaved(backStack, key.projectId, id, pop) },
            onDeleted = { ScreenMoves.projectDeleted(backStack, key.projectId) },
            onOpenRules = { id -> backStack.add(ProjectRulesRoute(id)) },
        )
    }
    entry<ProjectRulesRoute> { key ->
        dev.locus.feature.chat.ProjectRulesRoute(
            projectId = key.projectId,
            onBack = pop,
            // Linux is installed from Files → Linux (LINUX_INSTALL_PATH).
            onOpenLinux = { backStack.add(WorkspaceRoute()) },
        )
    }
}

/** A chat, and what opens from it or lists chats: the browser, Library, Tasks and Insights. */
internal fun EntryProviderScope<NavKey>.chatEntries(backStack: MutableList<NavKey>, pop: () -> Unit, appLock: AppLock) {
    // A locked chat asks for authentication first, however it was opened (docs/design/app-lock.md).
    entry<ChatRoute> { key ->
        ChatLockGate(appLock, key.conversationId, onBack = pop) {
            ChatScreen(
                conversationId = key.conversationId,
                draft = key.draft,
                onBack = pop,
                onOpenBrowser = { backStack.add(BrowserRoute()) },
                onOpenTerminal = { backStack.add(TerminalRoute) },
                onOpenChat = { id, draft -> backStack.add(ChatRoute(id, draft)) },
                onOpenProject = { backStack.add(ProjectRoute(it)) },
                focusMessageId = key.focusMessageId,
                startVoice = key.voice,
                // A sent file's Open: the Workspace's viewer on that file; back from it returns here.
                onOpenWorkspaceFile = { path -> backStack.add(WorkspaceRoute(openPath = path)) },
                onOpenActivity = { f -> backStack.add(ScreenMoves.taskActivity(f)) },
            )
        }
    }
    entry<BrowserRoute> { key ->
        BrowserScreen(
            onBack = pop,
            standalone = key.standalone,
            onOpenSavedLogins = { backStack.add(SettingsRoute(dev.locus.core.model.SettingsDestination.Logins)) },
        )
    }
    entry<LibraryRoute> { key -> LibraryScreen(onBack = pop, initialTab = key.tab, initialTemplate = key.template, onOpenChat = { backStack.add(ChatRoute(it)) }, suggestMemories = key.suggestMemories) }
    entry<TasksRoute> { TasksScreen(onBack = pop, onOpenChat = { backStack.add(ChatRoute(it)) }) }
    entry<AnalyticsRoute> { AnalyticsScreen(onBack = pop, onOpenConversation = { backStack.add(ChatRoute(it)) }, providerName = { r, name -> r.providerName(name) }) }
}

/** Settings and the on-device model screens. */
internal fun EntryProviderScope<NavKey>.settingsEntries(backStack: MutableList<NavKey>, pop: () -> Unit) {
    entry<SettingsRoute> { key ->
        SettingsScreen(
            initialPage = key.page,
            onBack = pop,
            onOpenConnectors = { backStack.add(LibraryRoute(tab = 2)) },
            onUseMcpTemplate = { backStack.add(LibraryRoute(tab = 2, template = it)) },
            onOpenAgentSetup = { backStack.add(PersonaRoute) },
            onRunSetup = { backStack.add(OnboardingRoute) },
            onOpenLinux = { backStack.add(LinuxHealthRoute) },
            onOpenOnDeviceModels = { backStack.add(OnDeviceModelsRoute) },
            onOpenActivity = { backStack.add(ActivityRoute()) },
            // After an import: Library → Memory with the suggestion sheet open (docs/design/import-chats.md).
            onSuggestMemories = { backStack.add(LibraryRoute(tab = 0, suggestMemories = true)) },
        )
    }
    entry<OnDeviceModelsRoute> {
        OnDeviceModelsScreen(
            dev.locus.feature.settings.ondevice.OnDeviceNavigation(
                back = pop,
                search = { backStack.add(OnDeviceSearchRoute()) },
                model = { backStack.add(OnDeviceModelRoute(it.encode())) },
            ),
        )
    }
    entry<OnDeviceSearchRoute> { key ->
        OnDeviceSearchScreen(onBack = pop, onOpen = { backStack.add(OnDeviceModelRoute(it.encode())) }, query = key.query)
    }
    entry<OnDeviceModelRoute> { key ->
        val model = dev.locus.feature.settings.ondevice.ModelKey.parse(key.key)
        if (model == null) {
            LaunchedEffect(key) { pop() }
        } else {
            OnDeviceModelScreen(model, onBack = pop, onOpenChat = { backStack.add(ChatRoute(it)) }, onSearch = { backStack.add(OnDeviceSearchRoute(it)) })
        }
    }
}

/**
 * The Workspace, Linux health and packages, and the terminal. [newChat] creates a chat and calls back
 * with its id (ShareViewModel.newChat).
 */
internal fun EntryProviderScope<NavKey>.workspaceEntries(
    backStack: MutableList<NavKey>,
    pop: () -> Unit,
    newChat: (open: (conversationId: String) -> Unit) -> Unit,
) {
    entry<WorkspaceRoute> { key ->
        WorkspaceScreen(
            onBack = pop,
            onOpenTerminal = { backStack.add(TerminalRoute) },
            onOpenBrowser = { backStack.add(BrowserRoute(standalone = true)) },
            onOpenHealth = { backStack.add(LinuxHealthRoute) },
            openPath = key.openPath,
        )
    }
    val backToLinuxCard: () -> Unit = { ScreenMoves.backToLinuxCard(backStack) }
    entry<LinuxHealthRoute> {
        LinuxHealthScreen(
            onBack = pop,
            onOpenTerminal = { backStack.add(TerminalRoute) },
            onSetUpLinux = backToLinuxCard,
            onOpenPackages = { backStack.add(LinuxPackagesRoute) },
        )
    }
    entry<LinuxPackagesRoute> {
        LinuxPackagesScreen(onBack = pop, onOpenTerminal = { backStack.add(TerminalRoute) }, onSetUpLinux = backToLinuxCard)
    }
    entry<TerminalRoute> {
        TerminalScreen(
            onBack = pop,
            // A new chat with the selection in its composer; the user decides whether to send it.
            onAsk = { draft -> newChat { id -> backStack.add(ChatRoute(id, draft)) } },
            onInstallLinux = { ScreenMoves.terminalToLinuxCard(backStack, pop) },
        )
    }
}

/** Activity: everything, one chat's, or one task's from its receipt. */
internal fun EntryProviderScope<NavKey>.activityEntry(backStack: MutableList<NavKey>, pop: () -> Unit, appLock: AppLock) {
    entry<ActivityRoute> { key ->
        val task = key.taskSince?.let { since ->
            key.conversationId?.let { chat ->
                dev.locus.core.model.TaskActivityFilter(
                    chat, since, key.taskUntil ?: Long.MAX_VALUE,
                    key.taskDecisions.mapNotNull { n -> dev.locus.core.model.ApprovalDecision.entries.firstOrNull { it.name == n } }.toSet(),
                    key.taskLabel ?: stringResource(R.string.app_activity_this_task),
                )
            }
        }
        // Activity narrowed to one chat shows what it did, so a locked chat's asks first too.
        val chat = key.conversationId
        if (chat != null) {
            ChatLockGate(appLock, chat, onBack = pop) {
                ActivityScreen(onBack = pop, onOpenConversation = { backStack.add(ChatRoute(it)) }, conversationId = chat, task = task)
            }
        } else {
            ActivityScreen(onBack = pop, onOpenConversation = { backStack.add(ChatRoute(it)) }, conversationId = null, task = task)
        }
    }
}

/** First-run setup (also re-run from Settings) and the agent's identity. */
internal fun EntryProviderScope<NavKey>.setupEntries(backStack: MutableList<NavKey>, pop: () -> Unit) {
    entry<OnboardingRoute> {
        OnboardingScreen(
            onOpenWorkspace = { backStack.add(WorkspaceRoute()) },
            onFinish = { chatId -> ScreenMoves.finishSetup(backStack, chatId) },
            onExit = pop,
        )
    }
    entry<PersonaRoute> { PersonaScreen(onBack = pop) }
}
