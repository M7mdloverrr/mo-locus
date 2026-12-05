package dev.locus.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.CardGroup
import dev.locus.core.designsystem.GroupDivider
import dev.locus.core.designsystem.ListRow
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.LocusIcons
import dev.locus.core.designsystem.LocusSheet
import dev.locus.core.designsystem.SectionLabel
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.ThemeMode
import dev.locus.core.designsystem.ThemePalette

@Composable
internal fun themeModeName(mode: ThemeMode): String = stringResource(
    when (mode) {
        ThemeMode.System -> R.string.settings_theme_mode_system
        ThemeMode.Light -> R.string.settings_theme_mode_light
        ThemeMode.Dark -> R.string.settings_theme_mode_dark
        ThemeMode.Black -> R.string.settings_theme_mode_black
    },
)

@Composable
internal fun themePaletteName(palette: ThemePalette): String = stringResource(
    when (palette) {
        ThemePalette.Moss -> R.string.settings_theme_palette_moss
        ThemePalette.Ocean -> R.string.settings_theme_palette_ocean
        ThemePalette.Rose -> R.string.settings_theme_palette_rose
        ThemePalette.Violet -> R.string.settings_theme_palette_violet
        ThemePalette.Amber -> R.string.settings_theme_palette_amber
    },
)

/** The Theme sheet: light or dark, then the main colour. A pick applies at once. */
@Composable
internal fun ThemeSheet(
    mode: ThemeMode,
    palette: ThemePalette,
    onPick: (ThemeMode, ThemePalette) -> Unit,
    onDismiss: () -> Unit,
) {
    LocusSheet(title = stringResource(R.string.settings_theme_title), onDismiss = onDismiss) {
        Column {
            SectionLabel(stringResource(R.string.settings_theme_mode_section), SectionPadding)
            CardGroup {
                ThemeMode.entries.forEachIndexed { i, m ->
                    if (i > 0) GroupDivider()
                    ListRow(
                        title = themeModeName(m),
                        onClick = { onPick(m, palette) },
                        trailing = {
                            if (m == mode) Icon(LocusIcons.Check, contentDescription = stringResource(R.string.settings_theme_selected), tint = MaterialTheme.colorScheme.primary)
                        },
                    )
                }
            }
            SectionLabel(stringResource(R.string.settings_theme_palette_section), SectionPadding)
            CardGroup {
                ThemePalette.entries.forEachIndexed { i, p ->
                    if (i > 0) GroupDivider()
                    ListRow(
                        title = themePaletteName(p),
                        onClick = { onPick(mode, p) },
                        leading = { androidx.compose.foundation.layout.Box(Modifier.size(Spacing.xl).background(p.swatch(Locus.isDark), CircleShape)) },
                        trailing = {
                            if (p == palette) Icon(LocusIcons.Check, contentDescription = stringResource(R.string.settings_theme_selected), tint = MaterialTheme.colorScheme.primary)
                        },
                    )
                }
            }
        }
    }
}
