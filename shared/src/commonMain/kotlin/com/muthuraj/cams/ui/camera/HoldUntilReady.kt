package com.muthuraj.cams.ui.camera

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay

/**
 * Which keys to compose (bottom to top) when [current] is wanted and [shown] was the last one
 * that showed a picture: the shown one stays underneath until the current one is ready.
 * null current = nothing (e.g. the app is in the background).
 */
internal fun <K : Any> heldKeys(shown: K?, current: K?): List<K> = when {
    current == null -> emptyList()
    shown == null || shown == current -> listOf(current)
    else -> listOf(shown, current)
}

/**
 * The key that last showed a picture (see [HoldUntilReady]). A state holder of its own so the
 * caller can read [holding] in its scope without writing state during composition.
 */
@Stable
internal class HoldState<K : Any> {
    internal var shown by mutableStateOf<K?>(null)

    /** Keys to compose for [current] (null current: nothing, the shown one is forgotten). */
    fun keys(current: K?): List<K> = heldKeys(if (current == null) null else shown, current)

    /** An older picture stands in for [current] (the caller shows a spinner over it). */
    fun holding(current: K?): Boolean = keys(current).size > 1
}

@Composable
internal fun <K : Any> rememberHoldState(): HoldState<K> = remember { HoldState() }

/**
 * Shows [content] for [current]. When the key changes, the content of the last key that was
 * ready (showing a picture) stays composed UNDER the new one until the new one calls its
 * `onReady` (first frame at the requested time, or a failure the user must see), or for
 * [maxHoldMs] at the latest: then the old one is dropped and the new one shows as it is (a
 * frozen picture must not stand in for it forever; it does not count as ready either).
 * The new content must therefore draw nothing until it has a picture (transparent, not black).
 *
 * This replaces the black between two players (a player being recreated, live <-> recording)
 * with the old player's last frame: no bitmap copies, the outgoing player simply stays
 * (suspended: no decoding, no loading) for the second or two the new one needs. Content gets
 * `(key, isCurrent, hidden, onReady, onFailed)`; an outgoing content must not report events to the
 * controller any more. `hidden` = draw nothing yet (alpha 0; native views must also be
 * transparent until their first frame).
 */
@Composable
internal fun <K : Any> HoldUntilReady(
    state: HoldState<K>,
    current: K?,
    maxHoldMs: Long,
    modifier: Modifier = Modifier.fillMaxSize(),
    content: @Composable (key: K, isCurrent: Boolean, hidden: Boolean, onReady: () -> Unit, onFailed: () -> Unit) -> Unit,
) {
    val latest by rememberUpdatedState(current)
    // nothing composed: nothing to hold later either (written after composition)
    LaunchedEffect(current == null) { if (current == null) state.shown = null }
    val keys = state.keys(current)
    if (keys.size > 1) {
        LaunchedEffect(current) {
            delay(maxHoldMs)
            state.shown = null
        }
    }
    Box(modifier) {
        for (k in keys) {
            key(k) {
                val isCurrent = k == current
                // the incoming content is hidden while the outgoing one still holds its picture
                content(
                    k,
                    isCurrent,
                    isCurrent && keys.size > 1,
                    { if (k == latest) state.shown = k },
                    // a failure the user must see: drop the held picture, but a failed view is
                    // never "shown" (a later switch must not hold it)
                    { if (k == latest && state.shown != k) state.shown = null },
                )
            }
        }
    }
}
