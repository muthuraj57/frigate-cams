package com.muthuraj.cams.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

@Composable
internal actual fun dynamicColorScheme(dark: Boolean): ColorScheme? = null

@Composable
internal actual fun SystemBarsAppearance(dark: Boolean) {
    androidx.compose.runtime.SideEffect { com.muthuraj.cams.ui.IosSystemBars.setDark(dark) }
}
