@file:Suppress("MagicNumber")

package dev.locus.core.designsystem

import android.content.Context
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

/** How light or dark the app is: follow the phone, always light, always dark, or dark on pure black. */
enum class ThemeMode { System, Light, Dark, Black }

/** The app's main colour. [Moss] is the original palette; the others replace the primary colours only. */
enum class ThemePalette(
    private val light: LongArray?,
    private val dark: LongArray?,
) {
    Moss(null, null),
    Ocean(
        longArrayOf(0xFF1F5FA8, 0xFFFFFFFF, 0xFFD6E6F8, 0xFF0A2848),
        longArrayOf(0xFF9CC6F2, 0xFF00315C, 0xFF1A4676, 0xFFD3E5FA),
    ),
    Rose(
        longArrayOf(0xFFA8365F, 0xFFFFFFFF, 0xFFF8DAE5, 0xFF40081F),
        longArrayOf(0xFFF2A6C0, 0xFF5E0F2F, 0xFF7D2347, 0xFFFFD9E4),
    ),
    Violet(
        longArrayOf(0xFF6A42B8, 0xFFFFFFFF, 0xFFE6DCF8, 0xFF230A55),
        longArrayOf(0xFFCDB8FF, 0xFF38108A, 0xFF503099, 0xFFE9DDFF),
    ),
    Amber(
        longArrayOf(0xFF8A5A12, 0xFFFFFFFF, 0xFFF6E3C4, 0xFF2C1A00),
        longArrayOf(0xFFE9BE7A, 0xFF452B00, 0xFF5B3F0B, 0xFFFFDDB0),
    ),
    ;

    /** The swatch shown next to the name. */
    fun swatch(dark: Boolean): Color = Color((if (dark) this.dark else light)?.get(0) ?: if (dark) 0xFF8CCBBB else 0xFF2E6B5E)

    internal fun apply(base: ColorScheme, dark: Boolean): ColorScheme {
        val c = (if (dark) this.dark else light) ?: return base
        return base.copy(
            primary = Color(c[0]),
            onPrimary = Color(c[1]),
            primaryContainer = Color(c[2]),
            onPrimaryContainer = Color(c[3]),
        )
    }
}

/** The user's theme choice, kept on the phone and read by [LocusTheme]. Call [load] before the first screen. */
object ThemePrefs {
    private const val PREFS = "musaed_theme"
    var mode by mutableStateOf(ThemeMode.System)
        private set
    var palette by mutableStateOf(ThemePalette.Moss)
        private set

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        mode = ThemeMode.entries.firstOrNull { it.name == p.getString("mode", null) } ?: ThemeMode.System
        palette = ThemePalette.entries.firstOrNull { it.name == p.getString("palette", null) } ?: ThemePalette.Moss
    }

    fun set(context: Context, mode: ThemeMode, palette: ThemePalette) {
        this.mode = mode
        this.palette = palette
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("mode", mode.name).putString("palette", palette.name).apply()
    }

    /** Whether the app is dark, given whether the phone is. */
    fun resolveDark(systemDark: Boolean): Boolean = when (mode) {
        ThemeMode.System -> systemDark
        ThemeMode.Light -> false
        ThemeMode.Dark, ThemeMode.Black -> true
    }
}

internal fun ColorScheme.onBlack(): ColorScheme = copy(
    background = Color(0xFF000000),
    surface = Color(0xFF000000),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF0B0C0C),
    surfaceContainer = Color(0xFF121413),
    surfaceContainerHigh = Color(0xFF1A1C1B),
    surfaceContainerHighest = Color(0xFF222423),
)
