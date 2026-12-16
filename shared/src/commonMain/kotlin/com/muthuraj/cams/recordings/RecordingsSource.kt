package com.muthuraj.cams.recordings

import com.muthuraj.cams.net.FrigateClient
import com.muthuraj.cams.net.HttpStatusException
import com.muthuraj.cams.net.NotAuthenticatedException
import com.muthuraj.cams.net.Route
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart

/** Frigate's recordings API, as far as the timeline needs it (fake in tests). */
interface RecordingsSource {
    suspend fun days(camera: String, timeZone: String): List<RecordingDay>
    suspend fun segments(camera: String, after: Long, before: Long): List<RecordingSegment>
    suspend fun unavailable(camera: String, after: Long, before: Long): List<TimeRange>
    suspend fun motion(camera: String, after: Long, before: Long): List<MotionBucket>
    suspend fun previews(camera: String, after: Long, before: Long): List<PreviewClip>
    suspend fun previewFrames(camera: String, after: Long, before: Long): List<PreviewFrame>

    /**
     * Review items (alerts/detections) with start < [before] and end > [after], newest first,
     * at most [limit]. Frigate 0.18.2: `after` must be > 0 (0 or missing = the last 24 h) and
     * there is no ascending sort.
     */
    suspend fun reviews(camera: String, before: Long, after: Long, limit: Int): List<ReviewItem> = emptyList()

    /** Local days ("2020-03-02") in [timeZone] that have review items (`/api/review/summary`). */
    suspend fun reviewDays(camera: String, timeZone: String): List<String> = emptyList()
}

/** Over [FrigateClient] (route fallback, cookie, silent re-login). 404 = "nothing there". */
class FrigateRecordings(private val frigate: FrigateClient) : RecordingsSource {
    private suspend inline fun <reified T> getOrEmpty(path: String, empty: T): T {
        val response = frigate.get(path)
        return when {
            response.status == HttpStatusCode.NotFound -> empty
            response.status == HttpStatusCode.Unauthorized -> throw NotAuthenticatedException()
            response.status.value !in 200..299 -> throw HttpStatusException(response.status.value)
            else -> response.body()
        }
    }

    private fun cam(camera: String) = camera.encodeURLPathPart()

    override suspend fun days(camera: String, timeZone: String): List<RecordingDay> =
        getOrEmpty("/api/${cam(camera)}/recordings/summary?timezone=${timeZone.encodeURLParameter()}", emptyList())

    override suspend fun segments(camera: String, after: Long, before: Long): List<RecordingSegment> =
        getOrEmpty("/api/${cam(camera)}/recordings?after=$after&before=$before", emptyList())

    override suspend fun unavailable(camera: String, after: Long, before: Long): List<TimeRange> =
        getOrEmpty<List<RangeDto>>(
            "/api/recordings/unavailable?after=$after&before=$before&scale=$SCALE&cameras=${camera.encodeURLParameter()}",
            emptyList(),
        ).map { it.range }

    override suspend fun motion(camera: String, after: Long, before: Long): List<MotionBucket> =
        getOrEmpty(
            "/api/review/activity/motion?cameras=${camera.encodeURLParameter()}&after=$after&before=$before&scale=$SCALE",
            emptyList(),
        )

    override suspend fun previews(camera: String, after: Long, before: Long): List<PreviewClip> =
        getOrEmpty("/api/preview/${cam(camera)}/start/$after/end/$before", emptyList())

    override suspend fun previewFrames(camera: String, after: Long, before: Long): List<PreviewFrame> =
        getOrEmpty<List<String>>("/api/preview/${cam(camera)}/start/$after/end/$before/frames", emptyList())
            .mapNotNull(::parsePreviewFrame)

    override suspend fun reviews(camera: String, before: Long, after: Long, limit: Int): List<ReviewItem> =
        getOrEmpty(
            "/api/review?cameras=${camera.encodeURLParameter()}&before=$before&after=${after.coerceAtLeast(1)}&limit=$limit",
            emptyList(),
        )

    override suspend fun reviewDays(camera: String, timeZone: String): List<String> =
        getOrEmpty<kotlinx.serialization.json.JsonObject>(
            "/api/review/summary?cameras=${camera.encodeURLParameter()}&timezone=${timeZone.encodeURLParameter()}",
            kotlinx.serialization.json.JsonObject(emptyMap()),
        ).let(::reviewDaysOf)

    companion object {
        /** Bucket width (s) for gaps and motion. */
        const val SCALE = 30
    }
}

/** VOD HLS master playlist for [range] (whole seconds) on [route]'s base URL. */
fun FrigateClient.vodUrl(camera: String, range: TimeRange, route: Route): String =
    "${baseUrl(route)}/vod/${camera.encodeURLPathPart()}/start/${range.start.toLong()}/end/${range.end.toLong()}/master.m3u8"

/** Preview mp4 `src` (`/clips/previews/...`) on [route]'s base URL. */
fun FrigateClient.previewClipUrl(src: String, route: Route): String =
    baseUrl(route) + (if (src.startsWith("/")) src else "/$src")

fun FrigateClient.previewFrameUrl(file: String, route: Route): String =
    "${baseUrl(route)}/api/preview/${file.encodeURLPathPart()}/thumbnail.webp"

/** Frame of the recording at [time] (~0.3-0.8 s on the server). */
fun FrigateClient.recordingSnapshotUrl(camera: String, time: Double, route: Route, height: Int = 360): String =
    "${baseUrl(route)}/api/${camera.encodeURLPathPart()}/recordings/${time.toLong()}/snapshot.jpg?height=$height"
