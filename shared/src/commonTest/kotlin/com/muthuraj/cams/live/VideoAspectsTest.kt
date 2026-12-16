package com.muthuraj.cams.live

import com.muthuraj.cams.net.detectSizes
import com.russhwolf.settings.MapSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VideoAspectsTest {
    private fun near(expected: Float, actual: Float?, msg: String = "") =
        assertTrue(actual != null && abs(expected - actual) < 0.001f, "$msg expected $expected, was $actual")

    @Test
    fun learned_persistedAcrossRestarts() {
        val settings = MapSettings()
        val first = VideoAspects(settings)
        first.learnedLive("cam3", "cam3_sub", 600, 800)
        val restarted = VideoAspects(settings)
        near(600f / 800, restarted.forStream("cam3", "cam3_sub"), "same stream")
        near(600f / 800, restarted.forStream("cam3", "cam3_main"), "full stream seeded from the grid stream")
        near(600f / 800, restarted.forRecording("cam3"), "recording seeded from the camera")
        assertNull(restarted.forStream("cam1", "cam1"))
    }

    @Test
    fun streamValueWinsOverCameraValue() {
        val a = VideoAspects(MapSettings())
        a.learnedLive("cam", "sub", 640, 480) // squeezed 4:3 sub stream
        a.learnedLive("cam", "main", 1920, 1080)
        near(4f / 3, a.forStream("cam", "sub"), "own value")
        near(16f / 9, a.forStream("cam", "main"))
        near(16f / 9, a.forStream("cam", "other"), "unknown stream: the camera's latest")
    }

    @Test
    fun subStream_neverOverwritesTheMainStreamsCameraShape() {
        val settings = CountingSettings()
        val a = VideoAspects(settings)
        a.learnedLive("cam", "sub", 640, 480, main = false) // nothing known: fills the camera in
        near(4f / 3, a.forRecording("cam"))
        a.learnedLive("cam", "main", 1920, 1080, main = true)
        near(16f / 9, a.forRecording("cam"), "the main stream sets the camera's shape")
        val writes = settings.writes
        repeat(3) {
            a.learnedLive("cam", "sub", 640, 480, main = false) // grid tile again
            a.learnedLive("cam", "main", 1920, 1080, main = true) // camera screen again
        }
        near(16f / 9, a.forRecording("cam"), "the sub stream did not overwrite it")
        near(4f / 3, a.forStream("cam", "sub"))
        assertEquals(writes, settings.writes, "alternating grid/full: no settings rewrites")
    }

    private class CountingSettings(private val inner: MapSettings = MapSettings()) : com.russhwolf.settings.Settings by inner {
        var writes = 0
        override fun putString(key: String, value: String) {
            writes++
            inner.putString(key, value)
        }
    }

    @Test
    fun recording_ownValueFirst_andSharedWithLive() {
        val a = VideoAspects(MapSettings())
        a.learnedRecording("cam", 1920, 2160)
        near(1920f / 2160, a.forStream("cam", "full"), "live seeded from the recording")
        a.learnedLive("cam", "full", 1920, 1080)
        near(1920f / 2160, a.forRecording("cam"), "recording keeps its own")
        near(16f / 9, a.forStream("cam", "full"))
    }

    @Test
    fun configSeed_onlyWhenNothingLearned() {
        val settings = MapSettings()
        val a = VideoAspects(settings)
        assertTrue(a.unknown("cam3"))
        a.seedFromConfig(mapOf("cam3" to (600 to 800), "cam1" to (1280 to 720), "bad" to (0 to 720)))
        near(600f / 800, a.forStream("cam3", "cam3_main"), "seeded")
        assertFalse(a.unknown("cam3"))
        assertTrue(a.unknown("bad"))
        a.learnedLive("cam1", "cam1", 1920, 1440) // detect was scaled: the decoded shape wins
        near(4f / 3, a.forStream("cam1", "cam1"))
        a.seedFromConfig(mapOf("cam1" to (1280 to 720)))
        near(4f / 3, a.forStream("cam1", "cam1"), "a later seed never overrides a learned value")
        near(600f / 800, VideoAspects(settings).forRecording("cam3"), "seed persisted")
    }

    @Test
    fun changedValueUpdates_andClamp() {
        val settings = MapSettings()
        val a = VideoAspects(settings)
        a.learnedLive("cam", "s", 1920, 1080)
        a.learnedLive("cam", "s", 1080, 1920) // re-mounted camera: the new shape replaces it
        near(0.5625f, VideoAspects(settings).forStream("cam", "s"))
        a.learnedLive("cam", "s", 100, 1000)
        near(0.5f, a.forStream("cam", "s"), "clamped low")
        a.learnedLive("cam", "s", 4000, 1000)
        near(2.4f, a.forStream("cam", "s"), "clamped high")
        a.learnedLive("cam", "s", 0, 1000) // ignored
        near(2.4f, a.forStream("cam", "s"))
    }

    @Test
    fun decode_skipsGarbage() {
        val m = VideoAspects.decode("s:a=17778\nbroken\nc:b=x\n=5\nd:c=-3\nr:d=99999")
        assertEquals(setOf("s:a", "r:d"), m.keys)
        near(1.7778f, m["s:a"])
        near(2.4f, m["r:d"])
        assertEquals(m, VideoAspects.decode(VideoAspects.encode(m)))
    }

    @Test
    fun detectSizes_fromConfig() {
        val config = Json.parseToJsonElement(
            """{"cameras":{"cam1":{"detect":{"enabled":true,"width":1280,"height":720}},
               "cam3":{"detect":{"enabled":false,"width":600,"height":800}},
               "nodetect":{"ffmpeg":{}},"nulls":{"detect":{"width":null,"height":null}}}}""",
        ) as JsonObject
        assertEquals(mapOf("cam1" to (1280 to 720), "cam3" to (600 to 800)), detectSizes(config))
        assertEquals(emptyMap(), detectSizes(JsonObject(emptyMap())))
    }
}
