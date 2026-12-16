package com.muthuraj.cams.log

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@Composable
actual fun rememberShareLog(): (path: String) -> Unit {
    val context = LocalContext.current
    return remember(context) { { path: String -> shareLogFile(context, path) } }
}
