package com.muthuraj.cams.live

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
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.cinterop.readValue
import platform.AVFoundation.seekableTimeRanges
import platform.AVFoundation.seekToTime
import platform.AVFoundation.CMTimeRangeValue
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.setActive
import platform.AVFoundation.AVAssetVariant
import platform.AVFoundation.AVKeyValueStatusLoaded
import platform.AVFoundation.statusOfValueForKey
import platform.AVFoundation.loadValuesAsynchronouslyForKeys
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.asset
import platform.AVFoundation.variants
import platform.AVFoundation.AVMediaTypeAudio
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemErrorLogEvent
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemTrack
import platform.AVFoundation.AVPlayerLayer
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.currentItem
import platform.AVFoundation.errorLog
import platform.AVFoundation.preferredForwardBufferDuration
import platform.AVFoundation.setPreferredForwardBufferDuration
import platform.AVFoundation.isMuted
import platform.AVFoundation.mediaType
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.presentationSize
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.setMuted
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.tracks
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSLog
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import platform.QuartzCore.CATransaction
import platform.UIKit.UIColor
import platform.UIKit.UIView
import kotlin.time.TimeSource

/** UIView hosting an AVPlayerLayer that follows the view's bounds. */
@OptIn(ExperimentalForeignApi::class)
internal class PlayerContainerView(player: AVPlayer) : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    val playerLayer: AVPlayerLayer = AVPlayerLayer.playerLayerWithPlayer(player)

    init {
        playerLayer.videoGravity = AVLayerVideoGravityResizeAspect
        layer.addSublayer(playerLayer)
        // transparent until the first frame: a player loading over another one (see
        // HoldUntilReady) must let the old one's last frame show through, not black
        backgroundColor = UIColor.clearColor
        userInteractionEnabled = false
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        playerLayer.setFrame(bounds)
        CATransaction.commit()
    }
}

/**
 * Looks for audio in an item without blocking the main thread: the item's tracks (cheap; HLS
 * tracks appear as segments load) on each [poll], and the master playlist's variants (CODECS
 * with an audio codec: real devices may give HLS item tracks no asset track) loaded ONCE,
 * asynchronously. Stops looking once found or [giveUpMs] after the first poll (a stream
 * without audio is not polled forever). Main thread, except the variant completion handler.
 */
@OptIn(ExperimentalForeignApi::class)
internal class AudioProbe(private val item: AVPlayerItem, private val giveUpMs: Long = 15_000) {
    @kotlin.concurrent.Volatile
    private var variantAudio = false
    private var since: TimeSource.Monotonic.ValueTimeMark? = null

    /** False once audio was found or the probe gave up. */
    var looking = true
        private set

    /** Where audio was found ("track" / "variant"), or null (none yet / gave up). */
    fun poll(): String? {
        if (!looking) return null
        val start = since ?: TimeSource.Monotonic.markNow().also {
            since = it
            val asset = item.asset as? AVURLAsset
            asset?.loadValuesAsynchronouslyForKeys(listOf("variants")) {
                if (asset.statusOfValueForKey("variants", null) == AVKeyValueStatusLoaded) {
                    variantAudio = asset.variants.any { v -> (v as? AVAssetVariant)?.audioAttributes != null }
                }
            }
        }
        val found = when {
            item.tracks.any { (it as? AVPlayerItemTrack)?.assetTrack?.mediaType == AVMediaTypeAudio } -> "track"
            variantAudio -> "variant"
            else -> null
        }
        if (found != null || start.elapsedNow().inWholeMilliseconds > giveUpMs) looking = false
        return found
    }
}

// NSURLError codes meaning "never reached the server"
internal val CONNECT_ERRORS = setOf(-1001L, -1003L, -1004L, -1009L)

private val HTTP_401 = Regex("""\bHTTP 401\b|\b401 Unauthorized\b|\bUnauthorized\b""", RegexOption.IGNORE_CASE)

/**
 * AVPlayer error-log entries usually carry a negative CoreMedia code (e.g. -12938) and the
 * HTTP status only in the comment ("HTTP 401: Unauthorized"), so check both.
 */
internal fun isUnauthorized(status: Long, comment: String): Boolean = status == 401L || HTTP_401.containsMatchIn(comment)

/**
 * App-wide audio session policy for all players: while no player is audible the category is
 * Ambient (mixes with the user's music, respects the silent switch) and the session is
 * inactive; the first audible player switches to Playback + active, the last one going muted
 * or away switches back and deactivates with notifyOthers (their music resumes). Counting
 * means a muted/disposed player never deactivates while another one is still audible.
 */
@OptIn(ExperimentalForeignApi::class)
internal object AudioSessionPolicy {
    private var audible = 0
    private var configured = false

    fun ensureAmbient() {
        if (configured) return
        configured = true
        AVAudioSession.sharedInstance().setCategory(AVAudioSessionCategoryAmbient, null)
    }

    fun acquire() {
        audible++
        if (audible == 1) {
            val session = AVAudioSession.sharedInstance()
            session.setCategory(AVAudioSessionCategoryPlayback, null)
            session.setActive(true, null)
        }
    }

    fun release() {
        if (audible == 0) return
        audible--
        if (audible == 0) {
            val session = AVAudioSession.sharedInstance()
            session.setActive(false, AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, null)
            session.setCategory(AVAudioSessionCategoryAmbient, null)
        }
    }
}

/** Mutes/unmutes [player] and holds the audible audio session while unmuted (main thread). */
@Composable
internal fun AudibleEffect(player: AVPlayer, muted: Boolean) {
    DisposableEffect(player, muted) {
        AudioSessionPolicy.ensureAmbient()
        if (!muted) AudioSessionPolicy.acquire()
        player.setMuted(muted)
        onDispose {
            if (!muted) {
                player.setMuted(true)
                AudioSessionPolicy.release()
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun AVPlayerItem.toErrorEvent(url: String): PlayerEvent.Error {
    val error = error
    val log = errorLog()?.events?.lastOrNull() as? AVPlayerItemErrorLogEvent
    val status = log?.errorStatusCode ?: 0L
    val comment = log?.errorComment.orEmpty()
    val description = "${error?.domain}/${error?.code}: ${error?.localizedDescription}; log=$status $comment"
    return when {
        isUnauthorized(status, comment) -> PlayerEvent.Error(LiveError.UNAUTHORIZED, description)
        (error != null && error.domain == NSURLErrorDomain && error.code in CONNECT_ERRORS) ||
            (log?.errorDomain == NSURLErrorDomain && status in CONNECT_ERRORS) ->
            PlayerEvent.Error(LiveError.CONNECT, description, NSURL.URLWithString(url)?.host)
        else -> PlayerEvent.Error(LiveError.OTHER, description)
    }
}

/**
 * AVPlayer + AVPlayerLayer in a UIKitView. Headers: AVURLAssetHTTPHeaderFieldsKey on this
 * asset only (computed for the playlist URL; the follow-up hls/ URLs are on the same host).
 * AVFoundation re-sends these headers if the server redirects; there is no public hook to
 * refuse a redirect short of an AVAssetResourceLoaderDelegate, so this relies on the sidecar
 * never redirecting (verified: no Location on any live URL).
 * State is polled every 200 ms (simpler and safer than KVO from Kotlin/Native); HTTP 401s are
 * read from the item's error log (a 401 on a reload doesn't fail the item).
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalComposeUiApi::class)
@Composable
actual fun LivePlayer(
    url: String,
    headers: MediaHeaders,
    modifier: Modifier,
    muted: Boolean,
    onEvent: (PlayerEvent) -> Unit,
    suspended: Boolean,
) {
    val currentOnEvent by rememberUpdatedState(onEvent)
    val currentSuspended by rememberUpdatedState(suspended)
    val player = remember(url) { AVPlayer() }
    val view = remember(player) { PlayerContainerView(player) }

    DisposableEffect(player) {
        val nsUrl = NSURL.URLWithString(url)
        if (nsUrl == null) {
            currentOnEvent(PlayerEvent.Error(LiveError.OTHER, "bad URL"))
        } else {
            val options = mapOf<Any?, Any?>("AVURLAssetHTTPHeaderFieldsKey" to headers.headersFor(url))
            val asset = AVURLAsset.URLAssetWithURL(nsUrl, options)
            val item = AVPlayerItem.playerItemWithAsset(asset)
            item.setPreferredForwardBufferDuration(2.0)
            player.replaceCurrentItemWithPlayerItem(item)
            player.play()
        }
        onDispose {
            player.pause()
            player.replaceCurrentItemWithPlayerItem(null)
        }
    }

    AudibleEffect(player, muted)

    // outgoing (held under a newer player): paused on its last frame with a minimal forward
    // buffer (AVPlayer has no "stop loading but keep the picture"); current again: plays on
    // (seeked to the live edge first)
    val wasSuspended = remember(player) { BooleanArray(1) }
    LaunchedEffect(player, suspended) {
        val item = player.currentItem
        if (suspended) {
            wasSuspended[0] = true
            player.pause()
            item?.setPreferredForwardBufferDuration(1.0)
        } else if (wasSuspended[0]) {
            wasSuspended[0] = false
            item?.setPreferredForwardBufferDuration(2.0)
            // back to the live edge (paused, it fell behind by the hold's length)
            val range = (item?.seekableTimeRanges?.lastOrNull() as? NSValue)?.CMTimeRangeValue?.useContents {
                val from = CMTimeGetSeconds(start.readValue())
                from to from + CMTimeGetSeconds(duration.readValue())
            }
            val edge = range?.second
            if (item != null && range != null && edge != null && edge.isFinite() && range.first.isFinite()) {
                // a few segments behind the end, with tolerance so AVPlayer can start at a
                // segment boundary it already has (seeking into the last, partial segment stalls)
                val tolerance = CMTimeMakeWithSeconds(LIVE_EDGE_TOLERANCE_SEC, 600)
                item.seekToTime(
                    CMTimeMakeWithSeconds(maxOf(range.first, edge - LIVE_EDGE_BACKOFF_SEC), 600),
                    toleranceBefore = tolerance,
                    toleranceAfter = tolerance,
                    completionHandler = null,
                )
            }
            player.play()
        }
    }

    LaunchedEffect(player) {
        var probe: AudioProbe? = null
        var firstFrame = false
        var waiting = false
        var sizeSent = false
        var audioSent = false
        var errorEventsSeen = 0
        while (isActive) {
            delay(200)
            val item = player.currentItem ?: continue
            if (item.status == AVPlayerItemStatusFailed) {
                currentOnEvent(item.toErrorEvent(url))
                break
            }
            // a 401 on a playlist/segment reload (token expired while playing) doesn't fail
            // the item: AVPlayer keeps retrying and it would look like a stall. Re-login instead.
            val errorEvents = item.errorLog()?.events.orEmpty()
            if (errorEvents.size > errorEventsSeen) {
                val unauthorized = errorEvents.drop(errorEventsSeen)
                    .filterIsInstance<AVPlayerItemErrorLogEvent>()
                    .firstOrNull { isUnauthorized(it.errorStatusCode, it.errorComment.orEmpty()) }
                errorEventsSeen = errorEvents.size
                if (unauthorized != null) {
                    currentOnEvent(PlayerEvent.Error(LiveError.UNAUTHORIZED, "HTTP 401 on reload: ${unauthorized.URI}"))
                    break
                }
            }
            if (!sizeSent) {
                item.presentationSize.useContents {
                    if (width > 0 && height > 0) {
                        currentOnEvent(PlayerEvent.VideoSize(width.toInt(), height.toInt()))
                        sizeSent = true
                    }
                }
            }
            // HLS: the item's tracks appear (and get their asset tracks) only as segments load,
            // so a first look often sees video only; keep looking until audio is found
            if (currentSuspended) continue
            val audio = if (!audioSent && item.status == AVPlayerItemStatusReadyToPlay) {
                (probe ?: AudioProbe(item).also { probe = it }).poll()
            } else {
                null
            }
            if (audio != null) {
                logLive("live audio found via $audio (item tracks=${item.tracks.size})")
                currentOnEvent(PlayerEvent.HasAudio(true))
                audioSent = true
            }
            if (!firstFrame) {
                if (view.playerLayer.readyForDisplay && item.status == AVPlayerItemStatusReadyToPlay) {
                    firstFrame = true
                    currentOnEvent(PlayerEvent.FirstFrame)
                }
                continue
            }
            val nowWaiting = player.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
            if (nowWaiting != waiting) {
                waiting = nowWaiting
                currentOnEvent(if (nowWaiting) PlayerEvent.Buffering else PlayerEvent.Ready)
            }
        }
    }

    UIKitView(
        factory = { view },
        modifier = modifier,
        properties = UIKitInteropProperties(isInteractive = false, isNativeAccessibilityEnabled = false),
    )
}

internal actual fun platformLog(message: String) {
    // no variadic arguments: Kotlin values passed to NSLog's varargs crash; escape % instead
    NSLog("CamsLive ${message.replace("%", "%%")}")
}

/**
 * Resume this far behind the end of the seekable range: about 3 go2rtc segments (its last one
 * may be partial; AVPlayer's own live start also keeps ~3 target durations back).
 */
private const val LIVE_EDGE_BACKOFF_SEC = 5.0

/** Either side of [LIVE_EDGE_BACKOFF_SEC]: AVPlayer picks the exact spot (a segment start). */
private const val LIVE_EDGE_TOLERANCE_SEC = 2.0
