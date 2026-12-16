package com.muthuraj.cams.live

import android.content.Context
import android.util.Log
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
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import okhttp3.OkHttpClient
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * One OkHttp client (connection pool) for all players. Redirects are OFF: a 3xx becomes a
 * player error instead of carrying the cookie / secret header to another host.
 */
private val baseClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        // the sidecar may hold an init/segment request up to ~20 s while go2rtc waits for a keyframe
        .readTimeout(25, TimeUnit.SECONDS)
        .build()
}

/** Per-player client: same pool, headers computed per request URL (host policy + fresh token). */
internal fun mediaClient(headers: MediaHeaders): OkHttpClient =
    baseClient.newBuilder()
        .addInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            headers.headersFor(request.url.toString()).forEach { (name, value) -> builder.header(name, value) }
            chain.proceed(builder.build())
        }
        .build()

@OptIn(UnstableApi::class)
private fun buildPlayer(context: Context, url: String, headers: MediaHeaders): ExoPlayer {
    val dataSource = OkHttpDataSource.Factory(mediaClient(headers))
    val mediaSource = HlsMediaSource.Factory(dataSource)
        // the master playlist has CODECS: start without downloading a segment first
        .setAllowChunklessPreparation(true)
        .createMediaSource(
            MediaItem.Builder()
                .setUri(url)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .setLiveConfiguration(
                    // go2rtc: 0.5 s segments, short window → stay close to the edge
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(1_500)
                        .setMinOffsetMs(500)
                        .setMaxOffsetMs(6_000)
                        .setMinPlaybackSpeed(0.97f)
                        .setMaxPlaybackSpeed(1.05f)
                        .build()
                )
                .build()
        )
    val loadControl = DefaultLoadControl.Builder()
        .setBufferDurationsMs(
            /* minBufferMs = */ 2_000,
            /* maxBufferMs = */ 8_000,
            /* bufferForPlaybackMs = */ 300,
            /* bufferForPlaybackAfterRebufferMs = */ 1_000,
        )
        .build()
    // hardware decoders first; fall back to another decoder (e.g. software HEVC) if init fails
    val renderers = DefaultRenderersFactory(context)
        .setEnableDecoderFallback(true)
        .setMediaCodecSelector(emulatorLastCodecSelector)
    return ExoPlayer.Builder(context, renderers)
        .setLoadControl(loadControl)
        .build()
        .apply {
            setMediaSource(mediaSource)
            repeatMode = Player.REPEAT_MODE_OFF
            playWhenReady = true
        }
}

/**
 * Default decoder order, except the Android emulator's host-backed "goldfish" decoders go
 * last: its HEVC decoder accepts go2rtc's hvc1 streams but never outputs a frame. Real
 * devices have no goldfish decoders, so their order is unchanged.
 */
@OptIn(UnstableApi::class)
internal val emulatorLastCodecSelector = MediaCodecSelector { mimeType, secure, tunneling ->
    MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
        .sortedBy { it.name.contains("goldfish", ignoreCase = true) }
}

/**
 * Logs which video decoder [this] player got and the selector's first choice for the format
 * (a fallback / software decoder shows as name != preferred): "decoder live name=… preferred=…".
 */
@OptIn(UnstableApi::class)
internal fun ExoPlayer.addDecoderLog(kind: String) {
    addAnalyticsListener(object : AnalyticsListener {
        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            val mime = format.sampleMimeType ?: return
            val preferred = runCatching { emulatorLastCodecSelector.getDecoderInfos(mime, false, false).firstOrNull()?.name }.getOrNull()
            logLive("decoder $kind format=$mime ${format.width}x${format.height} preferred=$preferred")
        }

        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            logLive("decoder $kind name=$decoderName init=${initializationDurationMs}ms")
        }
    })
}

internal fun PlaybackException.toLiveEvent(): PlayerEvent.Error {
    var t: Throwable? = this
    var depth = 0
    while (t != null && depth < 10) {
        if (t is HttpDataSource.InvalidResponseCodeException) {
            val kind = if (t.responseCode == 401) LiveError.UNAUTHORIZED else LiveError.OTHER
            return PlayerEvent.Error(kind, "HTTP ${t.responseCode}")
        }
        if (t is UnknownHostException || t is ConnectException || t is NoRouteToHostException ||
            (t is SocketTimeoutException && t.message?.contains("connect", ignoreCase = true) == true)
        ) {
            val host = (this.cause as? HttpDataSource.HttpDataSourceException)?.dataSpec?.uri?.host
                ?: findDataSpecHost(this)
            return PlayerEvent.Error(LiveError.CONNECT, t.javaClass.simpleName, host)
        }
        t = t.cause
        depth++
    }
    return PlayerEvent.Error(LiveError.OTHER, "$errorCodeName: ${cause?.message ?: message}")
}

private fun findDataSpecHost(e: Throwable): String? {
    var t: Throwable? = e
    var depth = 0
    while (t != null && depth < 10) {
        if (t is HttpDataSource.HttpDataSourceException) return t.dataSpec.uri.host
        t = t.cause
        depth++
    }
    return null
}

@OptIn(UnstableApi::class)
@Composable
actual fun LivePlayer(
    url: String,
    headers: MediaHeaders,
    modifier: Modifier,
    muted: Boolean,
    onEvent: (PlayerEvent) -> Unit,
    suspended: Boolean,
) {
    val context = LocalContext.current
    val currentOnEvent by rememberUpdatedState(onEvent)
    val player = remember(url) { buildPlayer(context.applicationContext, url, headers) }

    DisposableEffect(player) {
        var firstFrame = false
        var audioSeen = false
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!firstFrame) {
                    firstFrame = true
                    currentOnEvent(PlayerEvent.FirstFrame)
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_BUFFERING -> currentOnEvent(PlayerEvent.Buffering)
                    Player.STATE_READY -> currentOnEvent(PlayerEvent.Ready)
                    Player.STATE_ENDED -> currentOnEvent(PlayerEvent.Error(LiveError.OTHER, "stream ended"))
                    Player.STATE_IDLE -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    // fell behind go2rtc's short window (e.g. a decoder hiccup): jump to the edge
                    player.seekToDefaultPosition()
                    player.prepare()
                    return
                }
                currentOnEvent(error.toLiveEvent())
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    val w = (videoSize.width * videoSize.pixelWidthHeightRatio).toInt()
                    currentOnEvent(PlayerEvent.VideoSize(w, videoSize.height))
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                // sticky: once audio was seen, a later partial track list doesn't hide the button
                if (!tracks.isEmpty && !audioSeen && tracks.containsType(C.TRACK_TYPE_AUDIO)) {
                    audioSeen = true
                    logLive("live audio track: " + tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                        .joinToString { g -> g.getTrackFormat(0).let { f -> "${f.sampleMimeType} ${f.sampleRate} Hz" } })
                    currentOnEvent(PlayerEvent.HasAudio(true))
                }
            }
        }
        player.addListener(listener)
        player.addDecoderLog("live")
        player.prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // outgoing (held under a newer player): stop() releases the decoder and stops fetching;
    // the TextureView keeps its last frame. Resumed at the live edge if it becomes current again.
    val stopped = remember(player) { BooleanArray(1) }
    LaunchedEffect(player, suspended) {
        if (suspended) {
            if (!stopped[0]) {
                stopped[0] = true
                player.stop()
                logLive("live player suspended: stopped (decoder released, no loading)")
            }
        } else if (stopped[0]) {
            stopped[0] = false
            player.seekToDefaultPosition()
            player.prepare()
        }
    }

    LaunchedEffect(player, muted) {
        player.volume = if (muted) 0f else 1f
        // audio focus only while audible (muted grid tiles must not stop the user's music)
        player.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
            /* handleAudioFocus = */ !muted,
        )
    }

    AndroidView(
        factory = { TextureView(it) },
        update = { view -> player.setVideoTextureView(view) },
        onRelease = { view -> player.clearVideoTextureView(view) },
        modifier = modifier,
    )
}

internal actual fun platformLog(message: String) {
    Log.i("CamsLive", message)
}
