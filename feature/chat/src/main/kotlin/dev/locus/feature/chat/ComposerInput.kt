package dev.locus.feature.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.result.ActivityResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController

/** What [LocusComposer]'s bar goes by: whether it can be used, the task's state, and what Send does now. */
@Immutable
internal data class ComposerFlags(
    val enabled: Boolean,
    val running: Boolean,
    /** The agent waits on a question: Send answers it. */
    val answering: Boolean,
    /** The Aside switch is on. */
    val aside: Boolean,
    /** Send asks a side question ([composerAsking]). */
    val asking: Boolean,
    val canSend: Boolean,
    /** Android's speech recognizer is there, for the mic. */
    val canListen: Boolean,
    /** Send from the keyboard's action key (home). */
    val imeSend: Boolean,
) {
    /** The + sheet, model, thinking, tools and mode controls: off while the agent works. */
    val controlsEnabled: Boolean get() = enabled && !running
}

/** A side question: the Aside switch is on, or the text is the `/btw` command; never where there are none ([hasAside] false). */
internal fun composerAsking(text: String, aside: Boolean, hasAside: Boolean): Boolean =
    hasAside && (aside || SideCommand.parse(text) != null)

/**
 * While the agent works, a typed message is queued for its next step (or answers its open question).
 * A side question needs words; attachments ([hasExtras]: files or a picked element) never go with it.
 */
internal fun composerCanSend(text: String, enabled: Boolean, running: Boolean, asking: Boolean, hasExtras: Boolean): Boolean =
    enabled && if (running || asking) text.isNotBlank() else text.isNotBlank() || hasExtras

/** The box's text after dictation: the words heard, after what's typed; null when nothing was heard. */
internal fun dictatedText(result: ActivityResult, text: String): String? =
    result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { spoken ->
        if (text.isBlank()) spoken else "$text $spoken"
    }

/** Voice input through Android's own speech recognizer, free-form. */
internal fun speechIntent(): Intent =
    Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)

/** Opens the camera app on a new file ([CameraCapture]), kept in [shot] until it returns; nothing when it can't. */
internal fun takePhoto(context: Context, shot: MutableState<String?>, camera: ManagedActivityResultLauncher<Uri, Boolean>) {
    runCatching {
        val uri = CameraCapture.newPhotoUri(context)
        shot.value = uri.toString()
        camera.launch(uri)
    }
}

/** The camera app returned: attach the photo it [saved], and forget the file either way. */
internal fun attachShot(saved: Boolean, shot: MutableState<String?>, onAttach: (List<Uri>) -> Unit) {
    val uri = shot.value?.let(Uri::parse)
    shot.value = null
    if (saved && uri != null) onAttach(listOf(uri))
}

/** The focus and listen keys last acted on, saved in [LocusComposer]: each key is acted on once. */
@Stable
internal class ComposerKeys(focusedState: MutableIntState, listenedState: MutableIntState) {
    var focused by focusedState
    var listened by listenedState
}

/** Each new [focusKey] above 0 puts the cursor in the box with the keyboard up (the quick settings tile). */
@Composable
internal fun FocusOnKey(focusKey: Int, keys: ComposerKeys, focus: FocusRequester) {
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(focusKey) {
        if (focusKey > keys.focused) {
            keys.focused = focusKey
            runCatching { focus.requestFocus() }
            keyboard?.show()
        }
    }
}

/** Each new [listenKey] above 0 starts dictation into the box (the Voice shortcut). */
@Composable
internal fun ListenOnKey(listenKey: Int, keys: ComposerKeys, canListen: Boolean, speech: ManagedActivityResultLauncher<Intent, ActivityResult>) {
    LaunchedEffect(listenKey) {
        if (listenKey > keys.listened && canListen) {
            keys.listened = listenKey
            runCatching { speech.launch(speechIntent()) }
        }
    }
}
