package com.muthuraj.cams.recordings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.muthuraj.cams.live.AudibleEffect
import com.muthuraj.cams.live.LiveError
import com.muthuraj.cams.live.MediaHeaders
import com.muthuraj.cams.live.AudioProbe
import com.muthuraj.cams.live.logLive
import platform.AVFoundation.rate
import com.muthuraj.cams.live.PlayerContainerView
import com.muthuraj.cams.live.isUnauthorized
import com.muthuraj.cams.live.toErrorEvent
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemErrorLogEvent
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.errorLog
import platform.AVFoundation.mediaType
import platform.AVFoundation.pause
import platform.AVFoundation.playImmediatelyAtRate
import platform.AVFoundation.presentationSize
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.setPreferredForwardBufferDuration
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.tracks
import platform.AVFoundation.enabled
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.kCMTimeZero
import platform.Foundation.NSURL
import platform.QuartzCore.CATransaction

private class IosSeekQueue(start: SeekCommand) {
    /**
     * The start position (id -1): always the FIRST seek once the item is ready. User seeks
     * that arrive before that wait behind it (they never replace it: the start seek is what
     * reveals the layer and enables play/rate, like the Android actual's SeekDone(-1)).
     */
    var start: SeekCommand? = start
    var running: SeekCommand? = null
    var pending: SeekCommand? = null
    var lastRequested: Int = Int.MIN_VALUE

    /** The start position was applied: play/pause/rate may be set from now on. */
    var started = false

    /** The layer is visible and SeekDone(-1) was sent (a few ticks after [started]). */
    var revealed = false

    /** Set by AVFoundation's completion handler (any thread), read by the poll loop. */
    @kotlin.concurrent.Volatile
    var completed: Int? = null
}

/**
 * AVPlayer VOD/mp4 player (same view + header policy as the live actual). Seeks are exact
 * (zero tolerance) and coalesced; AVPlayerItem refuses seeks before readyToPlay, so the
 * start position and early seeks wait for it (the start seek always runs first). State
 * polled every 40 ms. hev1-tagged HEVC (Frigate recordings from before
 * `apple_compatibility`) may not play on a device: the item fails and the error is reported.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalComposeUiApi::class)
@Composable
actual fun VodPlayer(
    url: String,
    headers: MediaHeaders,
    modifier: Modifier,
    startPositionSec: Double,
    seek: SeekCommand?,
    playing: Boolean,
    speed: Float,
    muted: Boolean,
    onEvent: (VodEvent) -> Unit,
    suspended: Boolean,
    detectAudio: Boolean,
    audioOff: Boolean,
) {
    val currentOnEvent by rememberUpdatedState(onEvent)
    val currentPlaying by rememberUpdatedState(playing)
    val currentSpeed by rememberUpdatedState(speed)
    val currentSuspended by rememberUpdatedState(suspended)
    // muted or broken audio: the item's audio tracks are disabled (re-applied as HLS tracks appear)
    val currentAudioOff by rememberUpdatedState(muted || audioOff)
    val player = remember(url) { AVPlayer() }
    // hidden until the start position is shown (not the item's first frame at 0 before the
    // start seek): it may be loading over an older player's last frame
    val view = remember(player) { PlayerContainerView(player).apply { playerLayer.opacity = 0f } }
    val seeks = remember(player) { IosSeekQueue(SeekCommand(-1, startPositionSec)) }

    DisposableEffect(player) {
        val nsUrl = NSURL.URLWithString(url)
        if (nsUrl == null) {
            currentOnEvent(VodEvent.Error(LiveError.OTHER, "bad URL"))
        } else {
            val options = mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to headers.headersFor(url))
            val item = AVPlayerItem.playerItemWithAsset(AVURLAsset.URLAssetWithURL(nsUrl, options))
            item.setPreferredForwardBufferDuration(FORWARD_BUFFER_SEC)
            player.replaceCurrentItemWithPlayerItem(item)
        }
        onDispose {
            player.pause()
            player.replaceCurrentItemWithPlayerItem(null)
        }
    }

    AudibleEffect(player, muted)

    LaunchedEffect(player, seek) {
        val cmd = seek ?: return@LaunchedEffect
        if (cmd.id == seeks.lastRequested) return@LaunchedEffect
        seeks.lastRequested = cmd.id
        seeks.pending = cmd // the newest user seek; the start seek (if not run yet) goes first
    }

    // `started` lives in the remembered queue: a plain local would be reset to false by every
    // recomposition, and later play/pause/speed changes would then be ignored
    fun applyRate() {
        if (!seeks.started) return
        if (currentPlaying && !currentSuspended) player.playImmediatelyAtRate(currentSpeed) else player.pause()
    }

    LaunchedEffect(player, playing, speed) { applyRate() }

    // outgoing (held under a newer player): paused on its last frame with a minimal forward
    // buffer, so it stops decoding and (nearly) loading; current again: normal buffer + rate
    LaunchedEffect(player, suspended) {
        player.currentItem?.setPreferredForwardBufferDuration(if (suspended) 1.0 else FORWARD_BUFFER_SEC)
        applyRate()
    }

    LaunchedEffect(player) {
        var firstFrame = false
        var waiting = false
        var sizeSent = false
        var audioSent = !detectAudio // muted previews never look for audio
        var probe: AudioProbe? = null
        var ended = false
        var errorEventsSeen = 0
        var lastPos = -1.0
        var tick = 0
        var revealAt = -1
        while (isActive) {
            delay(40)
            tick++
            val item = player.currentItem ?: continue
            if (item.status == AVPlayerItemStatusFailed) {
                val e = item.toErrorEvent(url)
                currentOnEvent(VodEvent.Error(e.kind, e.message, e.host))
                break
            }
            val errorEvents = item.errorLog()?.events.orEmpty()
            if (errorEvents.size > errorEventsSeen) {
                val unauthorized = errorEvents.drop(errorEventsSeen)
                    .filterIsInstance<AVPlayerItemErrorLogEvent>()
                    .firstOrNull { isUnauthorized(it.errorStatusCode, it.errorComment.orEmpty()) }
                errorEventsSeen = errorEvents.size
                if (unauthorized != null) {
                    currentOnEvent(VodEvent.Error(LiveError.UNAUTHORIZED, "HTTP 401: ${unauthorized.URI}"))
                    break
                }
            }
            if (item.status != AVPlayerItemStatusReadyToPlay) continue

            // seeks: the completion handler flags the finished one
            val done = seeks.completed
            val running = seeks.running
            if (running != null && done == running.id) {
                seeks.running = null
                seeks.completed = null
                if (running.id == START_ID) {
                    seeks.started = true
                    applyRate()
                    // reveal a couple of frames later: right after the seek the layer may
                    // still show the item's frame at 0 for a moment
                    revealAt = tick + REVEAL_TICKS
                } else {
                    currentOnEvent(VodEvent.SeekDone(running.id))
                }
            }
            if (!seeks.revealed && revealAt in 0..tick && view.playerLayer.readyForDisplay) {
                seeks.revealed = true
                CATransaction.begin()
                CATransaction.setDisableActions(true) // no implicit fade-in
                view.playerLayer.opacity = 1f
                CATransaction.commit()
                currentOnEvent(VodEvent.SeekDone(START_ID))
            }
            if (seeks.running == null) {
                val next = seeks.start ?: seeks.pending?.takeIf { seeks.revealed }
                if (next != null) {
                    if (next === seeks.start) seeks.start = null else seeks.pending = null
                    ended = false
                    val shownAt = CMTimeGetSeconds(player.currentTime())
                    if (next.id != START_ID && player.rate == 0f && !shownAt.isNaN() &&
                        kotlin.math.abs(shownAt - next.positionSec) < 0.01
                    ) {
                        // paused exactly there already (e.g. a preview's first seek = its start
                        // position); compared with the player's time, not the last seek (playback moves it)
                        currentOnEvent(VodEvent.SeekDone(next.id))
                    } else {
                        seeks.running = next
                        val id = next.id
                        player.seekToTime(
                            CMTimeMakeWithSeconds(next.positionSec, 600),
                            toleranceBefore = kCMTimeZero.readValue(),
                            toleranceAfter = kCMTimeZero.readValue(),
                        ) { _ -> seeks.completed = id }
                    }
                }
            }

            if (tick % 5 == 0) {
                item.tracks.forEach { t ->
                    val track = t as? AVPlayerItemTrack ?: return@forEach
                    if (track.assetTrack?.mediaType == AVMediaTypeAudio && track.enabled == currentAudioOff) {
                        track.enabled = !currentAudioOff
                    }
                }
            }
            if (!sizeSent) {
                item.presentationSize.useContents {
                    if (width > 0 && height > 0) {
                        currentOnEvent(VodEvent.VideoSize(width.toInt(), height.toInt()))
                        sizeSent = true
                    }
                }
            }
            // audio: tracks appear as segments load; checked every ~200 ms for a while only
            if (!audioSent && tick % 5 == 0 && !currentSuspended) {
                val p = probe ?: AudioProbe(item).also { probe = it }
                p.poll()?.let {
                    logLive("vod audio found via $it")
                    currentOnEvent(VodEvent.HasAudio(true))
                }
                if (!p.looking) audioSent = true
            }
            if (!firstFrame && view.playerLayer.readyForDisplay) {
                firstFrame = true
                currentOnEvent(VodEvent.FirstFrame)
            }
            val nowWaiting = player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
            if (nowWaiting != waiting) {
                waiting = nowWaiting
                currentOnEvent(if (nowWaiting) VodEvent.Buffering else VodEvent.Ready)
            }
            val pos = CMTimeGetSeconds(player.currentTime())
            if (tick % 6 == 0 && !pos.isNaN() && pos != lastPos) {
                lastPos = pos
                currentOnEvent(VodEvent.Position(pos))
            }
            val duration = CMTimeGetSeconds(item.duration)
            if (!ended && seeks.running == null && duration.isFinite() && duration > 0 && pos >= duration - 0.3) {
                ended = true
                currentOnEvent(VodEvent.Ended)
            }
        }
    }

    UIKitView(
        factory = { view },
        modifier = modifier,
        properties = UIKitInteropProperties(isInteractive = false, isNativeAccessibilityEnabled = false),
    )
}

private const val START_ID = -1
private const val FORWARD_BUFFER_SEC = 10.0

/** Poll ticks (40 ms) between the start seek's completion and showing the layer. */
private const val REVEAL_TICKS = 2
actual val canDropAudioTrack: Boolean = false
