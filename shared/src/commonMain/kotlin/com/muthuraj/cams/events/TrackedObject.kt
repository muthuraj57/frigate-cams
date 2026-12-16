package com.muthuraj.cams.events

import com.muthuraj.cams.net.FrigateClient
import com.muthuraj.cams.net.HttpStatusException
import com.muthuraj.cams.net.NotAuthenticatedException
import com.muthuraj.cams.net.Route
import io.ktor.client.call.body
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A Frigate tracked object (`/api/events`, what Frigate's Explore page lists): a person seen
 * from [startTime] to [endTime] (null: still in view), [score] 0..1 (the object's top score).
 */
data class TrackedObject(
    val id: String,
    val camera: String,
    val label: String,
    val subLabel: String?,
    val startTime: Double,
    val endTime: Double?,
    val score: Double?,
    val hasSnapshot: Boolean,
)

/**
 * One `/api/events` item. Observed on 0.18.2 (include_thumbnails=0): {"id":"1700000000.123456-abcdef",
 * "camera":"cam_a","label":"person","zones":[],"start_time":1700000000.12,"end_time":1700000005.25 (null in
 * progress),"has_clip":true,"has_snapshot":true,"sub_label":null|"Alice","top_score":null,"false_positive":null,
 * "data":{"score":0.885,"top_score":0.89,"max_severity":"alert","type":"object",...}}. The top-level
 * top_score is null on 0.14+; the score lives in data.
 */
@Serializable
internal data class EventDto(
    val id: String,
    val camera: String,
    val label: String = "",
    @SerialName("sub_label") val subLabel: JsonElement? = null,
    @SerialName("start_time") val startTime: Double,
    @SerialName("end_time") val endTime: Double? = null,
    @SerialName("top_score") val topScore: Double? = null,
    @SerialName("has_snapshot") val hasSnapshot: Boolean = false,
    val data: EventData? = null,
) {
    fun toObject() = TrackedObject(
        id = id,
        camera = camera,
        label = label,
        // a string, or [name, score] on some versions
        subLabel = when (val s = subLabel) {
            is JsonPrimitive -> s.contentOrNull
            is JsonArray -> (s.firstOrNull() as? JsonPrimitive)?.contentOrNull
            else -> null
        }?.takeIf { it.isNotBlank() },
        startTime = startTime,
        endTime = endTime,
        score = data?.topScore ?: data?.score ?: topScore,
        hasSnapshot = hasSnapshot,
    )
}

@Serializable
internal data class EventData(
    val score: Double? = null,
    @SerialName("top_score") val topScore: Double? = null,
)

/** Frigate's tracked-objects API (fake in tests). */
interface EventsSource {
    /**
     * Tracked objects of [cameras] (empty: all), newest first with start < [before] (null: now),
     * or oldest first with start > [after] when [ascending].
     */
    suspend fun events(cameras: Set<String>, before: Double?, after: Double?, limit: Int, ascending: Boolean = false): List<TrackedObject>
}

class FrigateEvents(private val frigate: FrigateClient) : EventsSource {
    override suspend fun events(
        cameras: Set<String>,
        before: Double?,
        after: Double?,
        limit: Int,
        ascending: Boolean,
    ): List<TrackedObject> {
        val query = buildString {
            append("/api/events?include_thumbnails=0&limit=").append(limit)
            append("&cameras=").append(if (cameras.isEmpty()) "all" else cameras.sorted().joinToString(",").encodeURLParameter())
            if (before != null) append("&before=").append(plainSeconds(before))
            if (after != null) append("&after=").append(plainSeconds(after))
            if (ascending) append("&sort=date_asc")
        }
        val response = frigate.get(query)
        return when {
            response.status == HttpStatusCode.NotFound -> emptyList()
            response.status == HttpStatusCode.Unauthorized -> throw NotAuthenticatedException()
            response.status.value !in 200..299 -> throw HttpStatusException(response.status.value)
            else -> response.body<List<EventDto>>().map { it.toObject() }
        }
    }
}

/** [t] as plain decimal seconds with microseconds ("1700000000.126545"; Double.toString may use E notation). */
internal fun plainSeconds(t: Double): String {
    val micros = kotlin.math.round(t * 1_000_000).toLong()
    val sign = if (micros < 0) "-" else ""
    val abs = kotlin.math.abs(micros)
    return "$sign${abs / 1_000_000}.${(abs % 1_000_000).toString().padStart(6, '0')}"
}

/** Frigate's cropped 175x175 thumbnail of a tracked object (what Explore shows). */
fun FrigateClient.eventThumbnailUrl(id: String, route: Route): String =
    "${baseUrl(route)}/api/events/${id.encodeURLPathPart()}/thumbnail.webp"
