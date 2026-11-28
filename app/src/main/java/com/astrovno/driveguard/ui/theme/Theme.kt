package com.astrovno.driveguard.ui.theme
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
private val DarkColors = darkColorScheme(
    primary = DG.Accent, onPrimary = DG.Background, secondary = DG.Accent,
    background = DG.Background, onBackground = DG.Text, surface = DG.Surface,
    onSurface = DG.Text, surfaceVariant = DG.Elevated, onSurfaceVariant = DG.Secondary,
    outline = DG.Outline, error = DG.Danger
)
private val LightColors = lightColorScheme(
    primary = Color(0xFF007F8C), onPrimary = Color.White, secondary = Color(0xFF007F8C),
    background = Color(0xFFF1F6F8), onBackground = Color(0xFF102C37),
    surface = Color.White, onSurface = Color(0xFF102C37),
    surfaceVariant = Color(0xFFE6F0F3), onSurfaceVariant = Color(0xFF526D79),
    outline = Color(0xFFC1D3DB), error = Color(0xFFD83333)
)
@Composable fun DriveGuardTheme(lightTheme: Boolean = false, content: @Composable () -> Unit) {
    SideEffect { DG.lightTheme = lightTheme }
    MaterialTheme(colorScheme = if (lightTheme) LightColors else DarkColors, typography = Typography, content = content)
}
