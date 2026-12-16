package com.muthuraj.cams.live

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay

/**
 * Frigate latest.jpg [url] (through the Ktor client: header/cookie/re-login), optionally
 * refreshed every [refreshMs] (0 = once). Two layers so a refresh doesn't flash: the hidden
 * one loads the next URL, the visible one switches only after it loaded (memory-cache hit).
 * A changed [url] (route flip) keeps the old picture until the new one arrived.
 */
@Composable
fun SnapshotImage(
    url: String?,
    refreshMs: Long,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    onLoaded: (Boolean) -> Unit = {},
) {
    var tick by remember { mutableLongStateOf(0L) }
    if (refreshMs > 0) {
        LaunchedEffect(refreshMs) {
            while (true) {
                delay(refreshMs)
                tick++
            }
        }
    }
    Box(modifier) {
        val nextUrl = url?.let { "$it&t=$tick" }
        var shownUrl by remember { mutableStateOf<String?>(null) }
        if (nextUrl != null && nextUrl != shownUrl) {
            AsyncImage(
                model = nextUrl,
                contentDescription = null,
                modifier = Modifier.fillMaxSize().alpha(0f),
                onSuccess = { shownUrl = nextUrl; onLoaded(true) },
                onError = { if (shownUrl == null) onLoaded(false) },
            )
        }
        shownUrl?.let {
            AsyncImage(
                model = it,
                contentDescription = contentDescription,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
