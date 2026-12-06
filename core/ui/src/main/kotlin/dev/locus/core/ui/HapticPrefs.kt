package dev.locus.core.ui

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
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

private const val MIN_GAP_MS = 45L
private const val FALLBACK_TICK_MS = 8L
private const val FALLBACK_TICK_AMPLITUDE = 70
private const val PREDEFINED_TICK_SDK = 29

/** A crisp, very short tick: the device's own TICK effect where it exists, else a few milliseconds at low strength. */
private fun tickEffect(): VibrationEffect =
    if (Build.VERSION.SDK_INT >= PREDEFINED_TICK_SDK) {
        VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
    } else {
        VibrationEffect.createOneShot(FALLBACK_TICK_MS, FALLBACK_TICK_AMPLITUDE)
    }

/**
 * A tick for each burst of streamed text, like typing: it fires when text has just arrived and at least
 * [MIN_GAP_MS] passed since the last tick, so fast streaming feels like a fast buzz, slow streaming like slow
 * taps, and nothing happens once the text stops. Reads [text] only inside a snapshot flow, so it never
 * recomposes the screen. Without a vibrator it falls back to Compose's own haptic.
 */
@SuppressLint("MissingPermission") // VIBRATE is declared in the app's manifest.
@Composable
fun StreamHaptics(text: () -> String) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val current by rememberUpdatedState(text)
    LaunchedEffect(Unit) {
        val vibrator = context.getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }
        val effect = tickEffect()
        var last = 0L
        var length = 0
        snapshotFlow { current().length }.collect { n ->
            val now = SystemClock.elapsedRealtime()
            if (n > length && now - last >= MIN_GAP_MS && HapticPrefs.enabled(context)) {
                if (vibrator != null) vibrator.vibrate(effect) else haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                last = now
            }
            length = n
        }
    }
}
