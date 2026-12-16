package com.muthuraj.cams.log

import androidx.compose.runtime.Composable

/** Returns a function that opens the system share sheet for a log file path. */
@Composable
expect fun rememberShareLog(): (path: String) -> Unit
