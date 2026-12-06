package dev.locus.core.ui

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback

/** The "light vibration while a reply types" switch. On by default; kept in its own small preferences file. */
object HapticPrefs {
    private const val FILE = "zoor_haptics"
    private const val KEY = "stream"

    fun enabled(context: Context): Boolean = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY, true)

    fun set(context: Context, on: Boolean) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
    }
}

private const val MIN_GAP_MS = 140L

/**
 * A soft tick while the reply grows, at most about 7 a second so it feels like typing and costs no battery
 * to speak of. Reads [text] only inside a snapshot flow, so it never recomposes the screen.
 */
@Composable
fun StreamHaptics(text: () -> String) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val current by rememberUpdatedState(text)
    LaunchedEffect(Unit) {
        var last = 0L
        var length = 0
        snapshotFlow { current().length }.collect { n ->
            val now = SystemClock.elapsedRealtime()
            if (n > length && now - last >= MIN_GAP_MS && HapticPrefs.enabled(context)) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                last = now
            }
            length = n
        }
    }
}
