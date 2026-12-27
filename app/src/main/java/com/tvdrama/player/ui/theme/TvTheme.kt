package com.tvdrama.player.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object TvColors {
    val BgDark = Color(0xFF0B0F17)
    val Surface = Color(0xFF151C28)
    val SurfaceElevated = Color(0xFF1E2738)
    val SurfaceFocused = Color(0xFF26334A)
    val Accent = Color(0xFFFF5A36)
    val AccentSoft = Color(0x33FF5A36)
    val TextPrimary = Color(0xFFF3F6FA)
    val TextSecondary = Color(0xFF98A6BD)
    val BorderIdle = Color(0xFF283448)
    val BorderFocused = Color(0xFFFF7A59)
    val Success = Color(0xFF22C55E)
}

private val TvDarkScheme = darkColorScheme(
    primary = TvColors.Accent,
    onPrimary = Color.White,
    background = TvColors.BgDark,
    onBackground = TvColors.TextPrimary,
    surface = TvColors.Surface,
    onSurface = TvColors.TextPrimary,
    surfaceVariant = TvColors.SurfaceElevated,
    onSurfaceVariant = TvColors.TextSecondary
)

@Composable
fun TvDramaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TvDarkScheme,
        content = content
    )
}
