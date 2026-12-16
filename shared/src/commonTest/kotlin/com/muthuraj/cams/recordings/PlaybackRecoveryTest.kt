package com.muthuraj.cams.recordings

import kotlin.test.Test
import kotlin.test.assertEquals

class PlaybackRecoveryTest {
    @Test
    fun audioGlitchTurnsAudioOffWithoutRecreating() {
        val r = PlaybackRecovery()
        assertEquals(RecoveryAction.DisableAudio, r.onTrouble(VodTrouble.AUDIO_GLITCH, audioOn = true))
        assertEquals(RecoveryAction.Ignore, r.onTrouble(VodTrouble.AUDIO_GLITCH, audioOn = false))
        assertEquals(0, r.retries)
    }

    @Test
    fun stuckWithAudioOnRetriesWithoutAudioForFree() {
        val r = PlaybackRecovery()
        assertEquals(RecoveryAction.Recreate(audioOff = true, nudgeSec = 0.0), r.onTrouble(VodTrouble.STUCK, audioOn = true))
        assertEquals(0, r.retries)
        // still stuck without audio: one nudged retry, then the error
        assertEquals(
            RecoveryAction.Recreate(audioOff = true, nudgeSec = PlaybackRecovery.STUCK_NUDGE_SEC),
            r.onTrouble(VodTrouble.STUCK, audioOn = false),
        )
        assertEquals(RecoveryAction.GiveUp, r.onTrouble(VodTrouble.STUCK, audioOn = false))
    }

    @Test
    fun fatalAudioErrorDropsAudio() {
        val r = PlaybackRecovery()
        assertEquals(RecoveryAction.Recreate(audioOff = true, nudgeSec = 0.0), r.onTrouble(VodTrouble.AUDIO_ERROR, audioOn = true))
    }

    @Test
    fun otherErrorsGetOneRetryKeepingAudio() {
        val r = PlaybackRecovery()
        assertEquals(RecoveryAction.Recreate(audioOff = false, nudgeSec = 0.0), r.onTrouble(VodTrouble.OTHER, audioOn = true))
        assertEquals(RecoveryAction.GiveUp, r.onTrouble(VodTrouble.OTHER, audioOn = true))
    }

    @Test
    fun progressAfterARetryEarnsItBack() {
        val r = PlaybackRecovery()
        r.onTrouble(VodTrouble.OTHER, audioOn = false)
        r.onProgress(100.0)
        r.onProgress(110.0)
        assertEquals(1, r.retries, "10 s is not enough")
        r.onProgress(115.0)
        assertEquals(0, r.retries)
        assertEquals(RecoveryAction.Recreate(audioOff = true, nudgeSec = 0.0), r.onTrouble(VodTrouble.OTHER, audioOn = false))
    }

    @Test
    fun resetStartsOver() {
        val r = PlaybackRecovery()
        r.onTrouble(VodTrouble.OTHER, audioOn = false)
        r.reset()
        assertEquals(RecoveryAction.Recreate(audioOff = true, nudgeSec = 0.0), r.onTrouble(VodTrouble.OTHER, audioOn = false))
    }

    @Test
    fun stallWatchCountsOnlyWhileWatchingWithoutProgress() {
        val w = StallWatch()
        assertEquals(0.0, w.onTick(0.0, 10.0, watching = true))
        assertEquals(2.0, w.onTick(2.0, 10.0, watching = true))
        assertEquals(0.0, w.onTick(3.0, 10.5, watching = true), "progress resets")
        assertEquals(1.0, w.onTick(4.0, 10.5, watching = true))
        assertEquals(0.0, w.onTick(20.0, 10.5, watching = false), "paused: no stall")
        assertEquals(1.0, w.onTick(21.0, 10.5, watching = true), "counting restarts from the last unwatched tick")
        assertEquals(13.0, w.onTick(33.0, 10.5, watching = true))
        w.reset(33.0)
        assertEquals(0.0, w.onTick(34.0, 10.5, watching = true))
    }
}

class StuckLimitTest {
    @Test
    fun limits() {
        assertEquals(StallWatch.STUCK_READY_SEC, StallWatch.stuckLimit(buffering = false, audioOn = true))
        assertEquals(StallWatch.STUCK_BUFFERING_AUDIO_SEC, StallWatch.stuckLimit(buffering = true, audioOn = true))
        assertEquals(StallWatch.STUCK_BUFFERING_SEC, StallWatch.stuckLimit(buffering = true, audioOn = false))
    }
}

class RecoveryWithoutAudioDropTest {
    @Test
    fun audioTroubleIsANormalRetryWhereAudioCantBeDropped() {
        val r = PlaybackRecovery()
        assertEquals(RecoveryAction.Ignore, r.onTrouble(VodTrouble.AUDIO_GLITCH, audioOn = true, canDropAudio = false))
        assertEquals(
            RecoveryAction.Recreate(audioOff = false, nudgeSec = PlaybackRecovery.STUCK_NUDGE_SEC),
            r.onTrouble(VodTrouble.STUCK, audioOn = true, canDropAudio = false),
        )
        assertEquals(1, r.retries)
        assertEquals(RecoveryAction.GiveUp, r.onTrouble(VodTrouble.STUCK, audioOn = true, canDropAudio = false))
    }
}
