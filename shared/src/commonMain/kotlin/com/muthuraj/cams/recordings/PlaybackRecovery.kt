package com.muthuraj.cams.recordings

/** Why a recording player is in trouble. */
enum class VodTrouble {
    /** The audio track misbehaves but the player still runs (e.g. timestamp jumps in the audio sink). */
    AUDIO_GLITCH,

    /** A fatal error from the audio path (audio renderer / sink). */
    AUDIO_ERROR,

    /** Playing with no progress (the player's own stuck detection or our watchdog). */
    STUCK,

    /** Any other fatal playback error (decoder, HTTP 5xx/404, parse error). */
    OTHER,
}

/** What to do about a [VodTrouble]. */
sealed interface RecoveryAction {
    /** Keep the player; turn its audio track off (video goes on, a note says audio is unavailable). */
    data object DisableAudio : RecoveryAction

    /** A new player at the last position (+ [nudgeSec]), audio off when [audioOff]. */
    data class Recreate(val audioOff: Boolean, val nudgeSec: Double) : RecoveryAction

    /** Show the error with a Retry button. */
    data object GiveUp : RecoveryAction

    /** Nothing to do (e.g. an audio glitch while audio is already off). */
    data object Ignore : RecoveryAction
}

/**
 * Automatic recovery for recording playback (pure; time and positions passed in).
 *
 * - Audio trouble while audio is on → audio off: a glitch keeps the player
 *   ([RecoveryAction.DisableAudio]); a fatal audio error or a stuck player recreates it with
 *   audio off. Turning audio off is free (not counted as a retry): broken audio is the
 *   common cause (a nearly empty AAC track makes the audio clock jump at every segment).
 * - Otherwise one automatic retry ([RecoveryAction.Recreate]; a stuck player is nudged
 *   [STUCK_NUDGE_SEC] forward past the spot), then [RecoveryAction.GiveUp].
 * - [PROGRESS_RESET_SEC] of real playback after a retry earns the retry back.
 * - [reset]: a user action (Retry, a new time, a new window).
 */
class PlaybackRecovery {
    var retries = 0
        private set
    private var retryAt: Double? = null

    /**
     * [canDropAudio]: the platform can really play a recording without its audio track
     * ([canDropAudioTrack]); where it can't, audio trouble gets the normal counted retry (an
     * "audio off" retry that changes nothing must not use up the attempts and end in an error).
     */
    fun onTrouble(trouble: VodTrouble, audioOn: Boolean, canDropAudio: Boolean = true): RecoveryAction {
        val dropAudio = audioOn && canDropAudio
        when (trouble) {
            VodTrouble.AUDIO_GLITCH -> return if (dropAudio) RecoveryAction.DisableAudio else RecoveryAction.Ignore
            VodTrouble.AUDIO_ERROR, VodTrouble.STUCK -> if (dropAudio) return RecoveryAction.Recreate(audioOff = true, nudgeSec = 0.0)
            VodTrouble.OTHER -> Unit
        }
        if (retries >= MAX_RETRIES) return RecoveryAction.GiveUp
        retries++
        retryAt = null
        return RecoveryAction.Recreate(audioOff = !audioOn, nudgeSec = if (trouble == VodTrouble.STUCK) STUCK_NUDGE_SEC else 0.0)
    }

    /** Player position (seconds) while playing: enough progress after a retry resets the count. */
    fun onProgress(positionSec: Double) {
        if (retries == 0) return
        val from = retryAt ?: positionSec.also { retryAt = it }
        if (positionSec - from >= PROGRESS_RESET_SEC) {
            retries = 0
            retryAt = null
        }
    }

    fun reset() {
        retries = 0
        retryAt = null
    }

    companion object {
        const val MAX_RETRIES = 1
        const val STUCK_NUDGE_SEC = 1.0
        const val PROGRESS_RESET_SEC = 15.0
    }
}

/**
 * Watchdog for "playing but not moving" (both platforms; the Android player also has its own
 * 10 s detector that reports an error). [onTick] every second with the player's last
 * reported position; [stalledFor] = seconds without progress while it should play.
 */
class StallWatch {
    private var lastPos = Double.NaN
    private var since = 0.0

    /** [watching]: playing a recording, not paused/scrubbing/seeking/failed. Returns seconds stalled. */
    fun onTick(nowSec: Double, positionSec: Double, watching: Boolean): Double {
        if (!watching || positionSec != lastPos) {
            lastPos = positionSec
            since = nowSec
            return 0.0
        }
        return nowSec - since
    }

    fun reset(nowSec: Double) {
        lastPos = Double.NaN
        since = nowSec
    }

    companion object {
        /** Show the spinner after this long without progress. */
        const val SPINNER_SEC = 1.0

        /** Ready but not moving: recover after this long. */
        const val STUCK_READY_SEC = 12.0

        /** Buffering (waiting for data): recover only after this long (slow networks need time). */
        const val STUCK_BUFFERING_SEC = 30.0

        /**
         * Buffering with the audio track on: a broken audio track never becomes ready (seen when
         * sound is turned on during a recording whose audio is nearly empty), so audio goes
         * off sooner; a false alarm only costs the audio (turning sound on again retries it).
         */
        const val STUCK_BUFFERING_AUDIO_SEC = 8.0

        fun stuckLimit(buffering: Boolean, audioOn: Boolean): Double = when {
            !buffering -> STUCK_READY_SEC
            audioOn -> STUCK_BUFFERING_AUDIO_SEC
            else -> STUCK_BUFFERING_SEC
        }
    }
}
