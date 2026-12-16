package com.muthuraj.cams.log

import androidx.compose.runtime.Composable

@Composable
actual fun rememberShareLog(): (path: String) -> Unit = ::shareLogFile
