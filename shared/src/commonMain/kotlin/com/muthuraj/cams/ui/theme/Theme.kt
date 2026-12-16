package com.muthuraj.cams.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.muthuraj.cams.data.ThemeMode

private val LightColors = lightColorScheme(
    primary = Color(0xFF2F5D8C),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD2E4FF),
    onPrimaryContainer = Color(0xFF001C37),
    secondary = Color(0xFF545F70),
    tertiary = Color(0xFFB3261E),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFA0C9FF),
    onPrimary = Color(0xFF00325A),
    primaryContainer = Color(0xFF15497F),
    onPrimaryContainer = Color(0xFFD2E4FF),
    secondary = Color(0xFFBCC7DB),
    tertiary = Color(0xFFF2B8B5),
)

/** Material 3 with dynamic color on Android 12+, a fixed blue scheme elsewhere. */
@Composable
fun CamsTheme(mode: ThemeMode, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colors = dynamicColorScheme(dark) ?: if (dark) DarkColors else LightColors
    SystemBarsAppearance(dark)
    MaterialTheme(colorScheme = colors, content = content)
}

/** Android 12+: wallpaper-based scheme; null elsewhere. */
@Composable
internal expect fun dynamicColorScheme(dark: Boolean): ColorScheme?

/** Keeps status/navigation bar icons readable when the app theme differs from the system's. */
@Composable
internal expect fun SystemBarsAppearance(dark: Boolean)
