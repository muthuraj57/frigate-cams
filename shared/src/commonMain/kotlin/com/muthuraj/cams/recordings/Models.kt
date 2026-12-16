package com.muthuraj.cams.recordings

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** `/api/<cam>/recordings/summary?timezone=` entry: a local day with recordings. */
@Serializable
data class RecordingDay(
    val day: String,
    val events: Int = 0,
    val hours: List<RecordingHour> = emptyList(),
)

@Serializable
data class RecordingHour(
    val hour: String,
    val events: Int = 0,
    val motion: Int = 0,
    val objects: Int = 0,
    val duration: Double = 0.0,
)

/** `/api/<cam>/recordings?after&before` row: one 8-17 s segment. */
@Serializable
data class RecordingSegment(
    @SerialName("start_time") val startTime: Double,
    @SerialName("end_time") val endTime: Double,
    val motion: Int? = null,
    val objects: Int? = null,
) {
    val range: TimeRange get() = TimeRange(startTime, endTime)
}

/** `/api/recordings/unavailable` row and the like. */
@Serializable
data class RangeDto(
    @SerialName("start_time") val startTime: Double,
    @SerialName("end_time") val endTime: Double,
) {
    val range: TimeRange get() = TimeRange(startTime, endTime)
}

/** `/api/review/activity/motion` bucket (scale seconds wide), motion 0..100. */
@Serializable
data class MotionBucket(
    @SerialName("start_time") val startTime: Double,
    val motion: Double = 0.0,
)

/** `/api/preview/<cam>/start/<s>/end/<e>` row: an hourly 320x180 H.264 preview mp4 (real time). */
@Serializable
data class PreviewClip(
    val src: String,
    val start: Double,
    val end: Double,
)

/**
 * `/api/review` row (only what the app uses). Observed: {"id","camera","start_time",
 * "end_time" (null while in progress),"severity":"alert"|"detection","thumb_path",
 * "data":{"detections","objects":["person"],"zones","audio",...},"has_been_reviewed"}.
 */
@Serializable
data class ReviewItem(
    val id: String = "",
    @SerialName("start_time") val startTime: Double,
    @SerialName("end_time") val endTime: Double? = null,
    val severity: String = "alert",
) {
    fun toEvent(now: Double): TimelineEvent = TimelineEvent(
        id,
        startTime,
        maxOf(endTime ?: now, startTime),
        if (severity == "detection") EventKind.DETECTION else EventKind.ALERT,
    )
}

enum class EventKind { ALERT, DETECTION, MOTION }

/** Something that happened on the timeline: a review item, or a burst of motion. */
data class TimelineEvent(val id: String, val start: Double, val end: Double, val kind: EventKind)

/**
 * Days with review items from a `/api/review/summary` body. Observed: {"last24Hours":{...},
 * "2020-03-02":{"day":"2020-03-02","reviewed_alert":0,"reviewed_detection":0,"total_alert":7,
 * "total_detection":0}, ...} (totals may be null).
 */
fun reviewDaysOf(summary: kotlinx.serialization.json.JsonObject): List<String> =
    summary.entries.mapNotNull { (key, value) ->
        val o = value as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
        fun total(name: String) = (o[name] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() ?: 0.0
        key.takeIf { it.length == 10 && it[4] == '-' && total("total_alert") + total("total_detection") > 0 }
    }.sorted()
