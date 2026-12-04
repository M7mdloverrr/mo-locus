package dev.locus.feature.browser

import android.content.ClipData
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.browser.BrowserState
import dev.locus.core.designsystem.AddressField
import dev.locus.core.designsystem.BrowserToolbar
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.ErrorState
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.Tone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** The address bar's state, remembered by [BrowserScreen] and read and written by its bar. */
@Stable
internal class BrowserBarState(editingState: MutableState<Boolean>, queryState: MutableState<String>, menuState: MutableState<Boolean>) {
    var editing by editingState
    var query by queryState
    var menu by menuState
}

/** Which of the browser screen's sheets are open, remembered by [BrowserScreen]. */
@Stable
internal class BrowserSheetState(
    showTabsState: MutableState<Boolean>,
    handingBackState: MutableState<Boolean>,
    confirmClearState: MutableState<Boolean>,
    clearingState: MutableState<Boolean>,
    clearErrorState: MutableState<String?>,
    detailsForState: MutableState<String?>,
) {
    var showTabs by showTabsState
    var handingBack by handingBackState
    var confirmClear by confirmClearState
    var clearing by clearingState
    var clearError by clearErrorState

    /** The approval whose Details sheet is open, by call id: it closes by itself once the request is answered anywhere. */
    var detailsFor by detailsForState
}

/**
 * System back: out of the address field, then back through the page's history, then out of the
 * browser, as in a mobile browser. While Locus drives, the page's history is its own, so back leaves.
 */
@Composable
internal fun BrowserBackHandler(ui: BrowserUi, bar: BrowserBarState, actions: BrowserActions) {
    BackHandler(enabled = browserBack(ui, bar.editing) != BrowserBack.Leave) {
        when (browserBack(ui, bar.editing)) {
            BrowserBack.EndPick -> actions.cancelPick()
            BrowserBack.EndEditing -> bar.editing = false
            BrowserBack.PageBack -> actions.navigate(AgentBrowser.UserNavigation.BACK)
            BrowserBack.Leave -> actions.onBack()
        }
    }
}

/** The bar: close, the address with reload, the tab count and the overflow menu. */
@Composable
internal fun BrowserTopBar(
    ui: BrowserUi,
    actions: BrowserActions,
    bar: BrowserBarState,
    sheets: BrowserSheetState,
    scope: CoroutineScope,
    feedback: LocusFeedback,
) {
    val state = ui.page
    BrowserToolbar(
        onClose = actions.onBack,
        closeLabel = stringResource(if (ui.standalone) R.string.browser_toolbar_close_standalone else R.string.browser_toolbar_close_chat),
        editing = bar.editing,
        // A thin progress line while loading, in place of the bar's hairline edge.
        progress = if (state.loading && !bar.editing) state.progress / 100f else null,
        actions = { ToolbarActions(ui, actions, bar, sheets, scope, feedback) },
    ) {
        BrowserAddress(ui, actions, bar, feedback)
    }
}

@Composable
private fun RowScope.ToolbarActions(
    ui: BrowserUi,
    actions: BrowserActions,
    bar: BrowserBarState,
    sheets: BrowserSheetState,
    scope: CoroutineScope,
    feedback: LocusFeedback,
) {
    val state = ui.page
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val clipLabel = stringResource(R.string.browser_clip_link)
    // Messages the click handlers below show, read here because a handler isn't a composable.
    val linkCopiedMessage = stringResource(R.string.browser_feedback_link_copied)
    val noAppMessage = stringResource(R.string.browser_feedback_no_app)
    // Only once a page opened a second tab (a sign-in pop-up, a link to a new tab).
    if (state.tabs.size > 1) TabCount(state.tabs.size) { sheets.showTabs = true }
    Box {
        IconButton(onClick = { bar.menu = true }) { Icon(LocusIcons.More, contentDescription = stringResource(R.string.browser_toolbar_more)) }
        BrowserMenu(
            expanded = bar.menu,
            onDismiss = { bar.menu = false },
            ui = ui,
            onNavigate = { bar.menu = false; actions.navigate(it) },
            onCopy = {
                bar.menu = false
                scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(clipLabel, state.url))) }
                feedback.show(linkCopiedMessage, Tone.Live)
            },
            onOpenElsewhere = {
                bar.menu = false
                if (!openElsewhere(context, state.url)) feedback.show(noAppMessage, Tone.Critical)
            },
            onClear = { bar.menu = false; sheets.clearError = null; sheets.confirmClear = true },
            onSavedLogins = actions.openSavedLogins?.let { open -> { bar.menu = false; open() } },
            onPick = { bar.menu = false; bar.editing = false; actions.startPick() },
        )
    }
}

@Composable
private fun BrowserAddress(ui: BrowserUi, actions: BrowserActions, bar: BrowserBarState, feedback: LocusFeedback) {
    val state = ui.page
    val canDrive = ui.userDriving && state.hasPage
    AddressField(
        address = displayHost(state.url),
        query = bar.query,
        onQueryChange = { bar.query = it },
        editing = bar.editing,
        onEditingChange = { bar.editing = it; if (it) bar.query = "" },
        onGo = {
            val typed = bar.query
            bar.editing = false
            if (typed.isNotBlank()) actions.go(typed) { message -> feedback.show(message, Tone.Critical) }
        },
        enabled = ui.userDriving,
        security = siteSecurityOf(state.url),
        // Reload (Stop while loading) inside the pill, where it acts on the address beside it.
        trailing = if (state.hasPage) {
            { ReloadOrStop(state, canDrive, actions) }
        } else {
            null
        },
    )
}

@Composable
private fun ReloadOrStop(state: BrowserState, canDrive: Boolean, actions: BrowserActions) {
    if (state.loading) {
        IconButton(onClick = { actions.navigate(AgentBrowser.UserNavigation.STOP) }, enabled = canDrive) {
            Icon(LocusIcons.Close, contentDescription = stringResource(R.string.browser_toolbar_stop))
        }
    } else {
        IconButton(onClick = { actions.navigate(AgentBrowser.UserNavigation.RELOAD) }, enabled = canDrive) {
            Icon(LocusIcons.Regenerate, contentDescription = stringResource(R.string.browser_toolbar_reload))
        }
    }
}

/** Attaches the picked element to the chat's next message, says so and goes back to the chat. */
internal fun attachPickThenLeave(actions: BrowserActions, feedback: LocusFeedback, attachedMessage: String): () -> Unit = {
    actions.attachPick { attached ->
        if (attached) {
            feedback.show(attachedMessage, Tone.Live)
            actions.onBack()
        }
    }
}

/** No page open yet: what the browser is for, in a chat or in the user's own browsing. */
@Composable
internal fun BrowserEmpty(standalone: Boolean) {
    EmptyState(
        stringResource(if (standalone) R.string.browser_empty_standalone_title else R.string.browser_empty_title),
        stringResource(if (standalone) R.string.browser_empty_standalone_message else R.string.browser_empty_message),
        icon = LocusIcons.Globe,
    )
}

/** Over the WebView's own error page, which is the browser engine's, not ours. */
@Composable
internal fun PageError(error: String, ui: BrowserUi, actions: BrowserActions) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        ErrorState(
            stringResource(R.string.browser_error_title),
            error,
            onRetry = if (ui.userDriving) ({ actions.navigate(AgentBrowser.UserNavigation.RELOAD) }) else null,
        )
    }
}

/**
 * Watching only while Locus drives: a tap would race its clicks. Tapping says how to take over.
 * While it waits for an answer the user may scroll to look, but a tap still needs Take over.
 */
@Composable
internal fun AgentDrivingOverlay(waiting: Boolean, actions: BrowserActions, feedback: LocusFeedback) {
    val overlayMessage = stringResource(if (waiting) R.string.browser_overlay_waiting else R.string.browser_overlay_using)
    val takeOverLabel = stringResource(R.string.browser_overlay_take_over)
    Box(
        Modifier.fillMaxSize().pointerInput(waiting) {
            watchOnly(
                waiting,
                onScroll = { step -> actions.scrollPage(step) },
                onTap = { feedback.show(overlayMessage, Tone.Live, action = takeOverLabel, onAction = actions.takeOver) },
            )
        },
    )
}

/** Swallows every touch: a tap calls [onTap]; while [waiting], a drag scrolls the page by whole pixels instead. */
private suspend fun PointerInputScope.watchOnly(waiting: Boolean, onScroll: (Int) -> Unit, onTap: () -> Unit) {
    val slop = viewConfiguration.touchSlop
    awaitPointerEventScope {
        while (true) {
            val down = awaitPointerEvent(PointerEventPass.Initial)
            down.changes.forEach { it.consume() }
            if (down.type != PointerEventType.Press) continue
            followPress(down.changes.first().position.y, slop, waiting, onScroll, onTap)
        }
    }
}

/** One press, from just after it went down at [start] until the last finger lifts. */
private suspend fun AwaitPointerEventScope.followPress(start: Float, slop: Float, waiting: Boolean, onScroll: (Int) -> Unit, onTap: () -> Unit) {
    var last = start
    var dragging = false
    var carry = 0f
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        event.changes.forEach { it.consume() }
        val y = event.changes.first().position.y
        if (waiting && !dragging && abs(y - start) > slop) {
            dragging = true
            last = y
        }
        if (dragging) {
            // Finger up, page down, as a scroll does; whole pixels, the remainder kept.
            carry += last - y
            last = y
            val step = carry.roundToInt()
            if (step != 0) {
                carry -= step
                onScroll(step)
            }
        }
        if (event.changes.none { it.pressed }) {
            if (!dragging) onTap()
            break
        }
    }
}
