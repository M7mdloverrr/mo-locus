package dev.locus.feature.browser

import android.content.res.Resources
import androidx.compose.ui.platform.LocalResources
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.text.style.TextOverflow
import dev.locus.core.designsystem.SiteSecurity
import dev.locus.core.designsystem.Sizes
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.browser.AgentBrowser
import dev.locus.core.browser.WebViewHost
import dev.locus.core.designsystem.Banner
import dev.locus.core.designsystem.IconSize
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedbackHost
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusScreen
import dev.locus.core.designsystem.LocusType
import dev.locus.core.designsystem.ProvideLocusFeedback
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.Stroke
import dev.locus.core.designsystem.SupportingText
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.rememberLocusFeedbackState
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.tools.QuestionAnswer
import dev.locus.core.ui.ApprovalCard
import dev.locus.core.ui.QuestionCard
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.dp

/** What the browser screen can ask for; the route wires it to [BrowserViewModel]. */
internal class BrowserActions(
    val onBack: () -> Unit,
    val takeOver: () -> Unit = {},
    val handBack: (note: String) -> Unit = {},
    val go: (input: String, onError: (String) -> Unit) -> Unit = { _, _ -> },
    val navigate: (AgentBrowser.UserNavigation) -> Unit = {},
    val selectTab: (Int) -> Unit = {},
    val closeTab: (Int) -> Unit = {},
    val answerDialog: (accept: Boolean, text: String?) -> Unit = { _, _ -> },
    val clearData: (onDone: (Boolean) -> Unit) -> Unit = {},
    val saveLogin: (username: String) -> Unit = {},
    val neverSaveLogin: () -> Unit = {},
    val dismissLogin: () -> Unit = {},
    /** Settings → Saved logins; null where the app can't open it, and then the menu doesn't offer it. */
    val openSavedLogins: (() -> Unit)? = null,
    /** The approval card's Allow and Deny, and its "Don't ask again" and "Allow site" answers. */
    val answerApproval: (callId: String, approved: Boolean) -> Unit = { _, _ -> },
    val rememberApproval: (callId: String, answer: ApprovalAnswer) -> Unit = { _, _ -> },
    /** Deny with the user's reason for the agent; null hides "Deny with a reason". */
    val denyWithReason: ((callId: String, reason: String) -> Unit)? = null,
    val answerQuestion: (callId: String, answer: QuestionAnswer) -> Unit = { _, _ -> },
    /** Scrolls the page by pixels while Locus waits for an answer (taps still need Take over). */
    val scrollPage: (dy: Int) -> Unit = {},
    /** "Pick an element" (docs/design/browser.md, "Element picker"): start, cancel, a tap and a drag while picking. */
    val startPick: () -> Unit = {},
    val cancelPick: () -> Unit = {},
    val pickAt: (fx: Float, fy: Float) -> Unit = { _, _ -> },
    val pickScroll: (dy: Int) -> Unit = {},
    /** Attaches the selection to the chat's next message; the callback says whether it worked. */
    val attachPick: (onDone: (Boolean) -> Unit) -> Unit = {},
)

/**
 * The full-screen browser: the page of the chat on screen, or the user's own browsing when [standalone]
 * (opened from the Workspace). See docs/design/browser.md, "Take over and hand back".
 */
@Composable
fun BrowserRoute(
    onBack: () -> Unit,
    standalone: Boolean = false,
    onOpenSavedLogins: (() -> Unit)? = null,
    viewModel: BrowserViewModel = hiltViewModel(),
) {
    // Before the first frame, so a chat's page never flashes up in the user's own browsing.
    remember(standalone) { standalone.also { if (it) viewModel.showStandalone() } }
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val activity = LocalContext.current.findActivity()
    // This screen hosts its own messages until the app root provides one host for every screen
    // (docs/design/design-system.md, migration step 1); then this host and the provider go.
    val feedbackState = rememberLocusFeedbackState()
    ProvideLocusFeedback(feedbackState) {
        BrowserScreen(
            ui,
            BrowserActions(
                onBack = onBack,
                takeOver = { viewModel.takeOver() },
                handBack = viewModel::handBack,
                go = { input, onError -> viewModel.go(input, onError) },
                navigate = { viewModel.navigate(it) },
                selectTab = { viewModel.selectTab(it) },
                closeTab = { viewModel.closeTab(it) },
                answerDialog = { accept, text -> viewModel.answerDialog(accept, text) },
                clearData = { done -> viewModel.clearData(done) },
                saveLogin = { viewModel.saveLogin(it) },
                neverSaveLogin = { viewModel.neverSaveLogin() },
                dismissLogin = viewModel::dismissLogin,
                openSavedLogins = onOpenSavedLogins,
                answerApproval = viewModel::answer,
                rememberApproval = viewModel::answerRemembering,
                denyWithReason = viewModel::denyWithReason,
                answerQuestion = viewModel::answerQuestion,
                scrollPage = viewModel::scrollPage,
                startPick = viewModel::startPick,
                cancelPick = viewModel::cancelPick,
                pickAt = viewModel::pickAt,
                pickScroll = viewModel::pickScroll,
                attachPick = viewModel::attachPick,
            ),
            snackbarHost = { LocusFeedbackHost(feedbackState) },
            page = {
                if (activity == null || LocalInspectionMode.current) {
                    PagePlaceholder()
                } else {
                    AndroidView(
                        factory = { WebViewHost(activity, viewModel.browser) },
                        modifier = Modifier.fillMaxSize(),
                        // Detach when leaving so the browser keeps working off screen at full size.
                        onRelease = { host -> host.release() },
                    )
                }
            },
        )
    }
}

/** No activity to host the page in, or a preview or screenshot: say where it goes rather than "nothing open". */
@Composable
internal fun PagePlaceholder() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        SupportingText(stringResource(R.string.browser_page_placeholder), style = LocusType.rowSupporting)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserScreen(
    ui: BrowserUi,
    actions: BrowserActions,
    snackbarHost: @Composable () -> Unit = {},
    page: @Composable () -> Unit = { PagePlaceholder() },
    // For screenshots of states a person reaches by tapping.
    startEditing: String? = null,
    startHandBack: String? = null,
    startDetails: String? = null,
    startClear: Boolean = false,
) {
    val state = ui.page
    val feedback = Locus.feedback
    // The approval whose Details sheet is open, by call id: it closes by itself once the request is answered anywhere.
    val detailsFor = rememberSaveable { mutableStateOf(startDetails) }

    LoginOfferSheet(ui.loginOffer, actions, feedback)
    val confirmClear = remember { mutableStateOf(startClear) }
    val clearing = remember { mutableStateOf(false) }
    val clearError = remember { mutableStateOf<String?>(null) }
    val showTabs = remember { mutableStateOf(false) }
    val editing = rememberSaveable { mutableStateOf(startEditing != null) }
    val query = rememberSaveable { mutableStateOf(startEditing.orEmpty()) }
    val handingBack = rememberSaveable { mutableStateOf(startHandBack != null) }
    val menu = rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val bar = BrowserBarState(editing, query, menu)
    val sheets = BrowserSheetState(showTabs, handingBack, confirmClear, clearing, clearError, detailsFor)

    BrowserBackHandler(ui, bar, actions)

    LocusScreen(
        stringResource(if (ui.standalone) R.string.browser_screen_title_standalone else R.string.browser_screen_title),
        snackbarHost = snackbarHost,
        topBar = { BrowserTopBar(ui, actions, bar, sheets, scope, feedback) },
        bottomBar = {
            Column(Modifier.navigationBarsPadding()) {
                // What Locus waits on, over the bottom of the page: the chat's own approval and question cards.
                WaitingDock(ui, actions, onDetails = { sheets.detailsFor = it })
                val picking = ui.pick
                if (picking != null) {
                    PickPanel(picking, onCancel = actions.cancelPick, onAttach = attachPickThenLeave(actions, feedback, stringResource(R.string.browser_pick_attached)))
                } else {
                    ControlBanner(ui, onTakeOver = actions.takeOver, onHandBack = { sheets.handingBack = true })
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    !state.hasPage -> BrowserEmpty(ui.standalone)
                    else -> {
                        page()
                        state.error?.let { error -> PageError(error, ui, actions) }
                        // Pick mode: a tap points at what's under it, a drag scrolls; nothing reaches the page.
                        ui.pick?.let { PickOverlay(it, onTap = actions.pickAt, onScroll = actions.pickScroll) }
                        if (ui.agentDriving) AgentDrivingOverlay(ui.waitingForAnswer, actions, feedback)
                    }
                }
            }
        }
    }

    if (sheets.handingBack) {
        var note by rememberSaveable { mutableStateOf(startHandBack.orEmpty()) }
        HandBackSheet(note, { note = it }, onConfirm = { actions.handBack(note); sheets.handingBack = false }, onDismiss = { sheets.handingBack = false })
    }
    ApprovalDetails(ui, sheets)
    if (sheets.showTabs) TabsSheet(state, actions, onDismiss = { sheets.showTabs = false })
    state.dialog?.let { dialog ->
        var answer by remember(dialog) { mutableStateOf(dialog.defaultText) }
        PageDialogSheet(dialog, state.url, answer, onAnswerChange = { answer = it }, actions)
    }
    if (sheets.confirmClear) ClearDataSheet(sheets, actions, feedback)
}

/**
 * Who drives the page, at the bottom: Locus asked for the user ("Your turn"), the user took over ("You
 * have control"), or Locus is browsing (Take over). Nothing when nobody is acting.
 */
@Composable
private fun ControlBanner(ui: BrowserUi, onTakeOver: () -> Unit, onHandBack: () -> Unit) {
    val state = ui.page
    val modifier = Modifier.padding(Spacing.lg)
    when {
        state.handoffReason != null -> Banner(state.handoffReason.orEmpty(), Tone.Caution, modifier, title = stringResource(R.string.browser_control_turn_title)) {
            // "Done", the word browser_ask_user's own description tells the model to use ("…, then tap Done"); it opens the same hand-back sheet.
            Button(onClick = onHandBack) { Text(stringResource(R.string.browser_control_turn_done)) }
        }
        state.userControl -> Banner(
            stringResource(if (state.agentWaiting) R.string.browser_control_user_waiting else R.string.browser_control_user_paused),
            Tone.Caution,
            modifier,
            title = stringResource(R.string.browser_control_user_title),
        ) { Button(onClick = onHandBack) { Text(stringResource(R.string.browser_control_user_hand_back)) } }
        // While Locus waits for an answer the card above takes this place: nothing is browsing then.
        ui.agentDriving && state.hasPage && !ui.waitingForAnswer -> Banner(
            stringResource(R.string.browser_control_agent_message),
            Tone.Live,
            modifier,
            title = stringResource(R.string.browser_control_agent_title),
        ) { Button(onClick = onTakeOver) { Text(stringResource(R.string.browser_control_agent_take_over)) } }
    }
}

/**
 * What the chat's agent waits on, at the bottom of the browser: its oldest approval request, else its
 * oldest question, as the chat's own cards (core/ui), with how many wait in all. The same requests as
 * the chat and the notification, so answering anywhere clears them everywhere. Nothing in the user's
 * own browsing, which has no chat. It scrolls within about half the screen (a large font), so the page
 * stays partly in view above it.
 */
@Composable
private fun WaitingDock(ui: BrowserUi, actions: BrowserActions, onDetails: (String) -> Unit) {
    val approval = ui.approvals.firstOrNull()
    val question = if (approval == null) ui.questions.firstOrNull() else null
    val total = ui.approvals.size + ui.questions.size
    val maxHeight = LocalConfiguration.current.screenHeightDp.dp * DOCK_MAX_SHARE
    // Always composed, so TalkBack hears a new request in it politely, without moving focus off the page.
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        if (approval != null || question != null) {
            val spoken = waitingAnnouncement(
                LocalResources.current,
                approval?.let { it.origin?.let { o -> stringResource(R.string.browser_dock_origin_wants, o.label, it.summary) } ?: it.summary },
                question?.question,
                total,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = Spacing.xl, end = Spacing.xl, top = Spacing.md)
                    .semantics(mergeDescendants = true) { contentDescription = spoken },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SupportingText(
                    stringResource(if (approval != null) R.string.browser_dock_approval else R.string.browser_dock_question),
                    Modifier.weight(1f).semantics { heading() },
                    style = LocusType.chip,
                )
                if (total > 1) SupportingText(stringResource(R.string.browser_dock_queue, total), style = LocusType.chip)
            }
        }
    }
    if (approval == null && question == null) return
    Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
        val cardModifier = Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)
        if (approval != null) {
            ApprovalCard(
                approval, actions.answerApproval, actions.rememberApproval, cardModifier,
                onDetails = { onDetails(approval.callId) },
                onDenyWithReason = actions.denyWithReason,
            )
        } else if (question != null) {
            QuestionCard(question, actions.answerQuestion, cardModifier, composerBelow = false)
        }
    }
}

/** At most this share of the screen's height for the waiting card; past it the card scrolls and the page stays in view. */
private const val DOCK_MAX_SHARE = 0.55f

/** "1 of 3": the request on show is the oldest; the rest follow as each is answered. */
internal fun queueText(resources: Resources, total: Int): String = resources.getString(R.string.browser_dock_queue, total)

/** What TalkBack says when something new waits: what it is, and how many wait in all. */
internal fun waitingAnnouncement(resources: Resources, approvalSummary: String?, question: String?, total: Int): String {
    val what = when {
        approvalSummary != null -> resources.getString(R.string.browser_dock_announce_approval, approvalSummary)
        question != null -> resources.getString(R.string.browser_dock_announce_question, question)
        else -> return ""
    }
    if (total <= 1) return what
    // The summary or question may end a sentence already (in any of the languages' punctuation); else it gets the end mark.
    val ended = what.trimEnd().let { if (it.lastOrNull() in SENTENCE_ENDS) it else it + resources.getString(R.string.browser_dock_announce_end) }
    return resources.getString(R.string.browser_dock_announce_queue, ended, queueText(resources, total))
}

private val SENTENCE_ENDS = listOf('.', '?', '!', '。', '？', '！')

/**
 * The overflow menu: what the page is (its title and full address, which the bar no longer shows),
 * then back and forward, the address's own actions, the saved logins, and clearing the browser's data. Back and forward
 * wait while Locus drives, as the address bar does.
 */
@Composable
internal fun BrowserMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    ui: BrowserUi,
    onNavigate: (AgentBrowser.UserNavigation) -> Unit,
    onCopy: () -> Unit,
    onOpenElsewhere: () -> Unit,
    onClear: () -> Unit,
    onSavedLogins: (() -> Unit)?,
    onPick: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss, modifier = Modifier.widthIn(max = Sizes.readable)) {
        BrowserMenuItems(ui, onNavigate, onCopy, onOpenElsewhere, onClear, onSavedLogins, onPick)
    }
}

/** The overflow's content, apart from its popup so a screenshot can draw it (Robolectric hangs on an open popup menu). */
@Composable
internal fun ColumnScope.BrowserMenuItems(
    ui: BrowserUi,
    onNavigate: (AgentBrowser.UserNavigation) -> Unit = {},
    onCopy: () -> Unit = {},
    onOpenElsewhere: () -> Unit = {},
    onClear: () -> Unit = {},
    onSavedLogins: (() -> Unit)? = null,
    onPick: () -> Unit = {},
) {
    val state = ui.page
    val canDrive = ui.userDriving && state.hasPage
    run {
        if (state.hasPage) {
            Column(
                Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm).semantics(mergeDescendants = true) {},
                verticalArrangement = Arrangement.spacedBy(Spacing.xxs),
            ) {
                Text(state.title.ifBlank { displayHost(state.url) }, style = LocusType.cardTitle, maxLines = 2, overflow = TextOverflow.Ellipsis)
                SupportingText(displayAddress(state.url), style = LocusType.mono, maxLines = 2)
            }
            HorizontalDivider(color = Locus.colors.hairline, thickness = Stroke.hairline)
        }
        DropdownMenuItem(
            text = { Text(stringResource(R.string.browser_menu_back)) },
            leadingIcon = { Icon(LocusIcons.ChevronLeft, null) },
            enabled = canDrive && state.canGoBack,
            onClick = { onNavigate(AgentBrowser.UserNavigation.BACK) },
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.browser_menu_forward)) },
            leadingIcon = { Icon(LocusIcons.ChevronRight, null) },
            enabled = canDrive && state.canGoForward,
            onClick = { onNavigate(AgentBrowser.UserNavigation.FORWARD) },
        )
        DropdownMenuItem(text = { Text(stringResource(R.string.browser_menu_copy_link)) }, leadingIcon = { Icon(LocusIcons.Copy, null) }, enabled = state.hasPage && state.url.isNotBlank(), onClick = onCopy)
        DropdownMenuItem(
            text = { Text(stringResource(R.string.browser_menu_open_elsewhere)) },
            leadingIcon = { Icon(LocusIcons.OpenExternal, null) },
            enabled = state.hasPage && isWebAddress(state.url),
            onClick = onOpenElsewhere,
        )
        // Point the chat's agent at something on the page; the user's own browsing has no chat to tell.
        if (!ui.standalone) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.browser_menu_pick)) },
                leadingIcon = { Icon(LocusIcons.Target, null) },
                enabled = ui.canPick,
                onClick = onPick,
            )
        }
        HorizontalDivider(color = Locus.colors.hairline, thickness = Stroke.hairline)
        // The browser's own data: the logins Locus can fill here, and clearing its cookies and history.
        if (onSavedLogins != null) {
            DropdownMenuItem(text = { Text(stringResource(R.string.browser_menu_saved_logins)) }, leadingIcon = { Icon(LocusIcons.Key, null) }, onClick = onSavedLogins)
        }
        DropdownMenuItem(text = { Text(stringResource(R.string.browser_menu_clear_data)) }, leadingIcon = { Icon(LocusIcons.Trash, null) }, onClick = onClear)
    }
}

/** What system back does on the browser screen, most local first. */
internal enum class BrowserBack { EndPick, EndEditing, PageBack, Leave }

internal fun browserBack(ui: BrowserUi, editing: Boolean): BrowserBack = when {
    ui.pick != null -> BrowserBack.EndPick
    editing -> BrowserBack.EndEditing
    ui.userDriving && ui.page.hasPage && ui.page.canGoBack -> BrowserBack.PageBack
    else -> BrowserBack.Leave
}

/** The host a person reads in the bar: "booking.com" for "https://www.booking.com/hotel/…"; the address as it is when it has none. */
internal fun displayHost(url: String): String {
    if (url.isBlank()) return ""
    val host = runCatching { java.net.URI(url).host }.getOrNull()
    return host?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: displayAddress(url)
}

internal fun siteSecurityOf(url: String): SiteSecurity = when {
    url.startsWith("https://", ignoreCase = true) -> SiteSecurity.Secure
    url.startsWith("http://", ignoreCase = true) -> SiteSecurity.NotSecure
    else -> SiteSecurity.Unknown
}

private fun isWebAddress(url: String) = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

/** Hands the page's address to the person's own browser or app; false when nothing can open it. */
internal fun openElsewhere(context: Context, url: String): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (_: ActivityNotFoundException) {
    false
}

/** "booking.com/hotel/…" for "https://www.booking.com/hotel/…": what a person reads in an address bar. */
internal fun displayAddress(url: String): String =
    url.removePrefix("https://").removePrefix("http://").removePrefix("www.").removeSuffix("/")

/** A small boxed number like a mobile browser's tab switcher. */
@Composable
internal fun TabCount(count: Int, onClick: () -> Unit) {
    val description = pluralStringResource(R.plurals.browser_toolbar_tabs, count, count)
    IconButton(onClick = onClick) {
        // Sized from the number, at least the icon size, so a large font grows the box instead of spilling out of it.
        Box(
            Modifier
                .sizeIn(minWidth = IconSize.medium, minHeight = IconSize.medium)
                // design-exception: the tab-switcher glyph is an icon drawn in code; its corner scales with the icon, not a surface radius
                .border(Stroke.bold, MaterialTheme.colorScheme.onSurface, RoundedCornerShape(IconSize.medium / 4))
                .semantics { contentDescription = description },
            contentAlignment = Alignment.Center,
        ) {
            Text(count.toString(), Modifier.padding(horizontal = Spacing.xs), style = LocusType.chip, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
