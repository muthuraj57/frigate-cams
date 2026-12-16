package com.muthuraj.cams.recordings

import android.content.Context
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.muthuraj.cams.live.MediaHeaders
import com.muthuraj.cams.live.logLive
import com.muthuraj.cams.live.emulatorLastCodecSelector
import com.muthuraj.cams.live.mediaClient
import com.muthuraj.cams.live.toLiveEvent
import com.muthuraj.cams.live.addDecoderLog
import com.muthuraj.cams.live.PlayerEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.File

/**
 * Disk cache for the hourly preview mp4s (~3.5 MB each, 6 keyframes per hour: an exact seek
 * decodes from an earlier keyframe, so the same byte ranges are read again and again while
 * scrubbing). VOD playlists/segments are never cached.
 */
@OptIn(UnstableApi::class)
internal object PreviewCache {
    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var appContext: Context? = null

    /** Called when the app graph is built, so [clear] works before any player ran. */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun dir(context: Context) = File(context.cacheDir, "preview-clips")

    fun get(context: Context): SimpleCache = cache ?: synchronized(this) {
        cache ?: SimpleCache(
            dir(context),
            LeastRecentlyUsedCacheEvictor(96L * 1024 * 1024),
            StandaloneDatabaseProvider(context),
        ).also { cache = it }
    }

    /** Sign-out: drop every cached clip (blocking). */
    fun clear() {
        synchronized(this) {
            val open = cache
            if (open != null) {
                open.keys.toList().forEach { runCatching { open.removeResource(it) } }
            } else {
                val context = appContext ?: return
                runCatching { SimpleCache.delete(dir(context), StandaloneDatabaseProvider(context)) }
            }
        }
    }
}

/** Android: ExoPlayer's [PreviewCache] does the caching inside the player. */
actual object PreviewClipCache {
    actual val wantsFiles: Boolean = false

    actual val generation: Int = 0

    actual fun localUrl(path: String): String? = null

    actual fun store(path: String, bytes: ByteArray, generation: Int): Boolean = false

    actual fun prepare() = Unit

    actual fun clear() = PreviewCache.clear()
}

private fun isHls(url: String) = url.substringBefore('?').endsWith(".m3u8")

@OptIn(UnstableApi::class)
private fun buildVodPlayer(context: Context, url: String, headers: MediaHeaders, startMs: Long, audioOff: Boolean): ExoPlayer {
    val http = OkHttpDataSource.Factory(mediaClient(headers))
    val mediaItem = MediaItem.Builder().setUri(url)
        .setMimeType(if (isHls(url)) MimeTypes.APPLICATION_M3U8 else MimeTypes.VIDEO_MP4)
        .build()
    val source: MediaSource = if (isHls(url)) {
        HlsMediaSource.Factory(http).setAllowChunklessPreparation(true).createMediaSource(mediaItem)
    } else {
        val cached: DataSource.Factory = CacheDataSource.Factory()
            .setCache(PreviewCache.get(context))
            .setUpstreamDataSourceFactory(http)
            // keyed by path: the LAN and remote URLs of a clip share one entry
            .setCacheKeyFactory { spec -> spec.uri.path ?: spec.uri.toString() }
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        ProgressiveMediaSource.Factory(cached).createMediaSource(mediaItem)
    }
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(5_000, 30_000, 500, 1_500)
        .build()
    val renderers = DefaultRenderersFactory(context)
        .setEnableDecoderFallback(true)
        .setMediaCodecSelector(emulatorLastCodecSelector)
    return ExoPlayer.Builder(context, renderers)
        .setLoadControl(loadControl)
        .build()
        .apply {
            setSeekParameters(SeekParameters.EXACT)
            // decided before prepare (no audio selection that is undone a moment later)
            if (audioOff) {
                trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
            }
            setMediaSource(source, startMs)
        }
}

@OptIn(UnstableApi::class)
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
    val context = LocalContext.current
    val currentOnEvent by rememberUpdatedState(onEvent)
    val player = remember(url) {
        buildVodPlayer(context.applicationContext, url, headers, (startPositionSec * 1000).toLong(), muted || audioOff)
    }
    // seek coalescing: one seek at a time, the newest pending one next
    val seeks = remember(player) { SeekQueue() }

    DisposableEffect(player) {
        var firstFrame = false
        var audioSeen = false
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!firstFrame) {
                    firstFrame = true
                    currentOnEvent(VodEvent.FirstFrame)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> currentOnEvent(VodEvent.Buffering)
                    Player.STATE_READY -> currentOnEvent(VodEvent.Ready)
                    Player.STATE_ENDED -> currentOnEvent(VodEvent.Ended)
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val e = error.toLiveEvent()
                currentOnEvent(VodEvent.Error(e.kind, e.message, e.host, error.vodTrouble()))
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val w = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt()
                    currentOnEvent(VodEvent.VideoSize(w, videoSize.height))
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                // sticky: once audio was seen, a later partial track list doesn't hide the button
                if (detectAudio && !tracks.isEmpty && !audioSeen && tracks.containsType(C.TRACK_TYPE_AUDIO)) {
                    audioSeen = true
                    logLive("vod audio track: " + tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                        .joinToString { g -> g.getTrackFormat(0).let { f -> "${f.sampleMimeType} ${f.sampleRate} Hz" } })
                    currentOnEvent(VodEvent.HasAudio(true))
                }
            }
        }
        player.addListener(listener)
        if (detectAudio) {
            player.addDecoderLog("vod") // not for the scrub preview players
            player.addAnalyticsListener(AudioGlitchWatch { currentOnEvent(VodEvent.AudioGlitch(it)) })
        }
        seeks.running = SeekCommand(-1, startPositionSec)
        player.prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(player, seek) {
        val cmd = seek ?: return@LaunchedEffect
        if (cmd.id == seeks.lastRequested) return@LaunchedEffect
        seeks.lastRequested = cmd.id
        if (seeks.running == null) {
            seeks.running = cmd
            player.seekTo((cmd.positionSec * 1000).toLong())
        } else {
            seeks.pending = cmd
        }
    }

    LaunchedEffect(player, playing, speed) {
        player.setPlaybackSpeed(speed)
        player.playWhenReady = playing
    }

    // outgoing (held under a newer player): stop() frees the decoder and stops buffering at
    // once; the TextureView keeps the last frame. Becoming current again re-prepares at the
    // same position.
    val stopped = remember(player) { BooleanArray(1) }
    LaunchedEffect(player, suspended) {
        if (suspended) {
            if (!stopped[0]) {
                stopped[0] = true
                player.stop()
                logLive("vod player suspended: stopped (decoder released, no loading)")
            }
        } else if (stopped[0]) {
            stopped[0] = false
            player.prepare()
        }
    }

    LaunchedEffect(player, muted, audioOff) {
        // muted or broken: no audio track at all. Muting by volume alone kept the audio renderer
        // as the playback clock, and a recording with a nearly empty audio track stalled the video.
        val off = muted || audioOff
        if (player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_AUDIO) != off) {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, off)
                .build()
        }
        player.volume = if (muted) 0f else 1f
        player.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            /* handleAudioFocus = */ !muted,
        )
    }

    // seek completion + position reports
    LaunchedEffect(player) {
        var lastPos = -1L
        var tick = 0
        while (isActive) {
            delay(40)
            val running = seeks.running
            val state = player.playbackState
            if (running != null && (state == Player.STATE_READY || state == Player.STATE_ENDED)) {
                seeks.running = null
                currentOnEvent(VodEvent.SeekDone(running.id))
                val next = seeks.pending
                if (next != null) {
                    seeks.pending = null
                    seeks.running = next
                    player.seekTo((next.positionSec * 1000).toLong())
                } else if (state == Player.STATE_ENDED) {
                    // the seek landed at the end: its Ended came while the seek was awaited
                    currentOnEvent(VodEvent.Ended)
                }
            }
            if (++tick % 6 == 0) {
                val pos = player.currentPosition
                if (pos != lastPos) {
                    lastPos = pos
                    currentOnEvent(VodEvent.Position(pos / 1000.0))
                }
            }
        }
    }

    AndroidView(
        factory = { TextureView(it) },
        update = { view -> player.setVideoTextureView(view) },
        onRelease = { view -> player.clearVideoTextureView(view) },
        modifier = modifier,
    )
}

/**
 * Classifies a fatal player error for [PlaybackRecovery]: the player's stuck detection
 * ("stuck playing with no progress", ERROR_CODE_TIMEOUT) and audio renderer / AudioTrack
 * failures are handled differently from other errors.
 */
@OptIn(UnstableApi::class)
internal fun PlaybackException.vodTrouble(): VodTrouble {
    val audioCodes = setOf(
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_OFFLOAD_WRITE_FAILED,
    )
    if (errorCode in audioCodes) return VodTrouble.AUDIO_ERROR
    val renderer = this as? androidx.media3.exoplayer.ExoPlaybackException
    if (renderer?.type == androidx.media3.exoplayer.ExoPlaybackException.TYPE_RENDERER &&
        renderer.rendererFormat?.sampleMimeType?.let(MimeTypes::isAudio) == true
    ) return VodTrouble.AUDIO_ERROR
    if (errorCode == PlaybackException.ERROR_CODE_TIMEOUT && (message.orEmpty() + cause?.message.orEmpty()).contains("stuck", ignoreCase = true)) {
        return VodTrouble.STUCK
    }
    return VodTrouble.OTHER
}

/**
 * Non-fatal audio trouble: the audio sink's "unexpected discontinuity" (audio timestamps that
 * jump, e.g. a few ms of audio per 10 s segment) and audio codec errors. One big jump (> 1 s)
 * or [MAX_SMALL_JUMPS] smaller ones = a glitch, reported once per player.
 */
@OptIn(UnstableApi::class)
private class AudioGlitchWatch(private val report: (String) -> Unit) : AnalyticsListener {
    private var smallJumps = 0
    private var reported = false

    private fun glitch(detail: String) {
        if (reported) return
        reported = true
        report(detail)
    }

    override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
        val d = audioSinkError as? AudioSink.UnexpectedDiscontinuityException
        if (d == null) {
            glitch("audio sink: ${audioSinkError.javaClass.simpleName}")
            return
        }
        val jumpMs = kotlin.math.abs(d.actualPresentationTimeUs - d.expectedPresentationTimeUs) / 1000
        if (jumpMs > 1_000 || ++smallJumps >= MAX_SMALL_JUMPS) glitch("audio timestamp jump ${jumpMs} ms")
    }

    override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
        glitch("audio codec: ${audioCodecError.javaClass.simpleName}")
    }

    companion object {
        const val MAX_SMALL_JUMPS = 3
    }
}

private class SeekQueue {
    var running: SeekCommand? = null
    var pending: SeekCommand? = null
    var lastRequested: Int = Int.MIN_VALUE
}
actual val canDropAudioTrack: Boolean = true
