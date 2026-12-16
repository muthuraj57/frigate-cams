package com.muthuraj.cams.recordings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.muthuraj.cams.live.LiveError
import com.muthuraj.cams.live.MediaHeaders

/** A seek to [positionSec] (playlist/file position). A new [id] = a new seek. */
data class SeekCommand(val id: Int, val positionSec: Double)

sealed interface VodEvent {
    data object FirstFrame : VodEvent
    data object Buffering : VodEvent
    data object Ready : VodEvent

    /** Seek [id] finished and its frame is shown (also sent for the start position as id -1). */
    data class SeekDone(val id: Int) : VodEvent

    /** Playback position, every ~250 ms while composed. */
    data class Position(val seconds: Double) : VodEvent
    data object Ended : VodEvent
    data class VideoSize(val width: Int, val height: Int) : VodEvent
    data class HasAudio(val hasAudio: Boolean) : VodEvent

    /** The audio misbehaves but the player still runs (e.g. audio timestamp jumps); [detail] for the log. */
    data class AudioGlitch(val detail: String) : VodEvent

    /** Fatal: the player stopped. [trouble] classifies it for [PlaybackRecovery]. */
    data class Error(
        val kind: LiveError,
        val message: String,
        val host: String? = null,
        val trouble: VodTrouble = VodTrouble.OTHER,
    ) : VodEvent
}

/**
 * Plays an on-demand [url]: a Frigate VOD HLS playlist (`.m3u8`, fMP4 avc1/hvc1/hev1) or a
 * progressive mp4 (hourly scrub previews). Starts at [startPositionSec]; [seek] commands are
 * coalesced (while one seek is running only the newest pending one is issued next), so a
 * drag can send a seek per frame. Exact seeks (no snapping to keyframes).
 * [playing] false = paused on the current frame. [speed] 1/2/4×.
 *
 * Same header/redirect policy as [com.muthuraj.cams.live.LivePlayer]: headers per request,
 * redirects never followed with them (Android); iOS relies on the server never redirecting.
 * One instance = one URL; it releases the native player when it leaves the composition.
 *
 * [suspended]: an outgoing player held under a newer one (see HoldUntilReady): it stops
 * decoding and loading at once but keeps showing its last frame; false again resumes it.
 * [detectAudio] false: never look for an audio track (muted preview players).
 * [audioOff]: the audio track is not played at all (broken audio in a recording; also while
 * [muted] on Android, so a bad audio track can't stall the video clock).
 */
@Composable
expect fun VodPlayer(
    url: String,
    headers: MediaHeaders,
    modifier: Modifier,
    startPositionSec: Double,
    seek: SeekCommand?,
    playing: Boolean,
    speed: Float,
    muted: Boolean,
    onEvent: (VodEvent) -> Unit,
    suspended: Boolean = false,
    detectAudio: Boolean = true,
    audioOff: Boolean = false,
)

/**
 * The recording player can really play without the audio track (Android: track selection
 * removes the audio renderer and its clock). iOS: AVPlayer gives no reliable way to drop the
 * muxed audio of an HLS stream (AVPlayerItemTrack.enabled may be ignored), so audio trouble is
 * retried normally there.
 */
expect val canDropAudioTrack: Boolean
