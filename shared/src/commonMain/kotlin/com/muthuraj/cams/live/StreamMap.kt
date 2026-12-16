package com.muthuraj.cams.live

import com.muthuraj.cams.config.CamsConfig

/** go2rtc stream names of one camera: [grid] (low-res, home tiles) and [full] (camera screen). */
data class CameraStreams(val grid: String, val full: String)

/**
 * Camera → live streams, from local.properties `cams.streams`
 * (`camera:gridStream:fullStream,...`). A camera that isn't listed uses a stream with its
 * own name for both (go2rtc in Frigate names restreams after the camera). A `camera:stream`
 * entry uses that stream for both. Malformed entries are skipped.
 */
class StreamMap(private val entries: Map<String, CameraStreams>) {
    fun streamsFor(camera: String): CameraStreams = entries[camera] ?: CameraStreams(camera, camera)
    fun gridStream(camera: String): String = streamsFor(camera).grid
    fun fullStream(camera: String): String = streamsFor(camera).full

    companion object {
        fun parse(spec: String): StreamMap {
            val map = LinkedHashMap<String, CameraStreams>()
            for (entry in spec.split(',')) {
                val parts = entry.split(':').map { it.trim() }
                if (parts.any { it.isEmpty() }) continue
                when (parts.size) {
                    2 -> map[parts[0]] = CameraStreams(parts[1], parts[1])
                    3 -> map[parts[0]] = CameraStreams(parts[1], parts[2])
                }
            }
            return StreamMap(map)
        }

        val fromConfig: StreamMap by lazy { parse(CamsConfig.STREAMS) }
    }
}
