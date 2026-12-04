package dev.locus

import androidx.navigation3.runtime.NavKey
import dev.locus.core.model.TaskActivityFilter

/**
 * The back-stack moves MainActivity's screens make beyond opening a route (LocusNavigation's entries). Kept out
 * of the composables so app/src/test can check them on a plain list.
 */
internal object ScreenMoves {
    /** Setup is done; [chatId] is the chat it started, if any. */
    fun finishSetup(backStack: MutableList<NavKey>, chatId: String?) {
        if (backStack.size > 1) {
            // Re-run from Settings: back to where it started, plus the chat if one was started.
            backStack.removeAt(backStack.lastIndex)
        } else {
            // First run: home replaces setup.
            backStack.add(ConversationsRoute)
            backStack.removeAt(0)
        }
        chatId?.let { backStack.add(ChatRoute(it)) }
    }

    /** A project was saved from its editor ([editedId] null for a new one): a new project opens on its own page. */
    fun projectSaved(backStack: MutableList<NavKey>, editedId: String?, savedId: String, pop: () -> Unit) {
        pop()
        if (editedId == null) backStack.add(ProjectRoute(savedId))
    }

    /** A project was deleted from its editor: back past the deleted project's page too. */
    fun projectDeleted(backStack: MutableList<NavKey>, projectId: String?) {
        backStack.removeAll { it is ProjectEditRoute || (it as? ProjectRoute)?.projectId == projectId }
    }

    /** Linux is installed from the Workspace's card, which the health and packages screens open from. */
    fun backToLinuxCard(backStack: MutableList<NavKey>) {
        // Any Workspace entry: one opened on a file shows its list once that file is closed or gone.
        while (backStack.size > 1 && backStack.lastOrNull() !is WorkspaceRoute) backStack.removeLastOrNull()
        if (backStack.lastOrNull() !is WorkspaceRoute) backStack.add(WorkspaceRoute())
    }

    /** The terminal's "Install Linux": the Linux card at the top of the Workspace, back to it when the terminal was opened from there. */
    fun terminalToLinuxCard(backStack: MutableList<NavKey>, pop: () -> Unit) {
        if (backStack.getOrNull(backStack.lastIndex - 1) is WorkspaceRoute) pop()
        else { backStack.removeLastOrNull(); backStack.add(WorkspaceRoute()) }
    }

    /** A task receipt's activity: its chat and helpers in its time span, with its decisions (by name, sorted). */
    fun taskActivity(filter: TaskActivityFilter): ActivityRoute =
        ActivityRoute(filter.conversationId, filter.since, filter.until, filter.decisions.map { it.name }.sorted(), filter.label)
}
