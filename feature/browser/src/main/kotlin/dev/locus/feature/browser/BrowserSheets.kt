package dev.locus.feature.browser

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.browser.BrowserState
import dev.locus.core.browser.LoginOffer
import dev.locus.core.browser.PendingDialog
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.ConfirmSheet
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.Tone
import dev.locus.core.model.SiteOrigin
import dev.locus.core.ui.ApprovalDetailsSheet
import dev.locus.core.ui.SaveLoginSheet

/** "Save this login?" after the user signed in themselves (docs/design/browser.md, "Saved logins"). */
@Composable
internal fun LoginOfferSheet(offer: LoginOffer?, actions: BrowserActions, feedback: LocusFeedback) {
    if (offer == null) return
    val loginMessage = stringResource(if (offer.isUpdate) R.string.browser_feedback_login_updated else R.string.browser_feedback_login_saved)
    SaveLoginSheet(
        host = SiteOrigin.host(offer.origin),
        username = offer.username,
        isUpdate = offer.isUpdate,
        onSave = { user -> actions.saveLogin(user); feedback.show(loginMessage, Tone.Live) },
        onNever = actions.neverSaveLogin,
        onDismiss = actions.dismissLogin,
    )
}

/** Hand back to Locus, with an optional note for it. */
@Composable
internal fun HandBackSheet(note: String, onNoteChange: (String) -> Unit, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmSheet(
        title = stringResource(R.string.browser_handback_title),
        message = stringResource(R.string.browser_handback_message),
        confirmLabel = stringResource(R.string.browser_handback_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        content = {
            OutlinedTextField(
                note, onNoteChange, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.browser_handback_note)) },
                placeholder = { Text(stringResource(R.string.browser_handback_note_placeholder)) },
                maxLines = 4,
            )
        },
    )
}

/**
 * The approval card's Details, over the page. Only while that request still waits: answered in the
 * chat or the notification, it goes from the run state and the sheet goes with it.
 */
@Composable
internal fun ApprovalDetails(ui: BrowserUi, sheets: BrowserSheetState) {
    val callId = sheets.detailsFor ?: return
    val request = ui.approvals.firstOrNull { it.callId == callId }
    if (request == null) {
        LaunchedEffect(callId) { sheets.detailsFor = null }
    } else {
        ApprovalDetailsSheet(request, onDismiss = { sheets.detailsFor = null })
    }
}

/** The page's tabs: switch to one or close it. */
@Composable
internal fun TabsSheet(state: BrowserState, actions: BrowserActions, onDismiss: () -> Unit) {
    LocusSheet(title = stringResource(R.string.browser_tabs_title), subtitle = stringResource(R.string.browser_tabs_subtitle), onDismiss = onDismiss) {
        CardGroup {
            state.tabs.forEachIndexed { i, tab ->
                if (i > 0) GroupDivider()
                ListRow(
                    tab.title.ifBlank { stringResource(R.string.browser_tabs_untitled) },
                    subtitle = displayAddress(tab.url),
                    onClick = { actions.selectTab(i); onDismiss() },
                    leading = if (i == state.activeTab) {
                        { Icon(LocusIcons.Check, contentDescription = stringResource(R.string.browser_tabs_current), tint = Locus.colors.live) }
                    } else {
                        null
                    },
                    trailing = { IconButton(onClick = { actions.closeTab(i) }) { Icon(LocusIcons.Close, contentDescription = stringResource(R.string.browser_tabs_close)) } },
                )
            }
        }
    }
}

/**
 * A page's confirm() or prompt(), which pauses it; the agent can answer it too. Swiping the sheet
 * away answers Cancel, as the page's own dialog would.
 */
@Composable
internal fun PageDialogSheet(dialog: PendingDialog, url: String, answer: String, onAnswerChange: (String) -> Unit, actions: BrowserActions) {
    ConfirmSheet(
        title = stringResource(
            R.string.browser_dialog_title,
            url.substringAfter("://").substringBefore('/').ifBlank { stringResource(R.string.browser_dialog_this_page) },
        ),
        message = dialog.message,
        confirmLabel = stringResource(R.string.browser_dialog_ok),
        onConfirm = { actions.answerDialog(true, answer) },
        onDismiss = { actions.answerDialog(false, null) },
        content = if (dialog.type == "prompt") {
            { OutlinedTextField(answer, onAnswerChange, Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.browser_dialog_answer)) }) }
        } else {
            null
        },
    )
}

/** Clearing the browser's data, with its progress and a failure shown next to Try again. */
@Composable
internal fun ClearDataSheet(sheets: BrowserSheetState, actions: BrowserActions, feedback: LocusFeedback) {
    val clearedMessage = stringResource(R.string.browser_feedback_data_cleared)
    val clearFailedMessage = stringResource(R.string.browser_clear_failed)
    ConfirmSheet(
        title = stringResource(R.string.browser_clear_title),
        message = stringResource(R.string.browser_clear_message),
        confirmLabel = stringResource(R.string.browser_clear_confirm),
        tone = Tone.Critical,
        busy = sheets.clearing,
        error = sheets.clearError,
        onDismiss = { sheets.confirmClear = false },
        onConfirm = {
            sheets.clearing = true
            sheets.clearError = null
            actions.clearData { cleared ->
                sheets.clearing = false
                val failed = clearFailedMessage
                when {
                    cleared -> {
                        sheets.confirmClear = false
                        feedback.show(clearedMessage, Tone.Live)
                    }
                    // Still open: say so where the user is looking, next to Try again.
                    sheets.confirmClear -> sheets.clearError = failed
                    else -> feedback.show(failed, Tone.Critical)
                }
            }
        },
    )
}
