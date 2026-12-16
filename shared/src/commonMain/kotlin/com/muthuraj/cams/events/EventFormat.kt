package com.muthuraj.cams.events

import com.muthuraj.cams.recordings.RecordingDay
import com.muthuraj.cams.recordings.TimeFormat
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/** "Today", "Yesterday", else "Mon 14 Dec" (in [format]'s zone). */
fun dayLabel(t: Double, now: Double, format: TimeFormat): String {
    val day = format.local(t).date
    val today = format.local(now).date
    return when (day) {
        today -> "Today"
        today.minus(DatePeriod(days = 1)) -> "Yesterday"
        else -> format.day(t)
    }
}

/** "32 s", "2 min 5 s", "1 h 3 min"; null end = still in view. */
fun durationLabel(start: Double, end: Double?): String {
    if (end == null) return "in progress"
    val s = (end - start).coerceAtLeast(0.0).toLong()
    return when {
        s < 60 -> "$s s"
        s < 3600 -> if (s % 60 == 0L) "${s / 60} min" else "${s / 60} min ${s % 60} s"
        else -> "${s / 3600} h ${(s % 3600) / 60} min"
    }
}

/** 0.89 -> "89%"; null = unknown. */
fun scoreLabel(score: Double?): String? = score?.takeIf { it.isFinite() && it >= 0 }?.let { "${kotlin.math.round(it * 100).toInt()}%" }

/** "Person", or "Person · Alice" with a sub label (e.g. a face/recogniser name). */
fun eventTitle(e: TrackedObject): String {
    val label = e.label.replace('_', ' ').replaceFirstChar { it.uppercase() }.ifBlank { "Object" }
    return if (e.subLabel != null) "$label · ${e.subLabel}" else label
}

/** One list section: a local day ([key] = "2020-03-02") and its objects, newest first. */
data class EventSection(val key: String, val start: Double, val items: List<TrackedObject>)

/** [items] (newest first) split into local days. */
fun sectionsByDay(items: List<TrackedObject>, format: TimeFormat): List<EventSection> {
    val out = ArrayList<EventSection>()
    var key: String? = null
    var current = ArrayList<TrackedObject>()
    for (e in items) {
        val k = format.dayKey(e.startTime)
        if (k != key) {
            if (key != null) out += EventSection(key, current.first().startTime, current)
            key = k
            current = ArrayList()
        }
        current += e
    }
    if (key != null) out += EventSection(key, current.first().startTime, current)
    return out
}

/**
 * Which hours of a camera have recordings (from its `/recordings/summary`): the list marks
 * objects whose hour has none as "no recording" (expired: motion recordings are kept 7 days,
 * tracked objects 14).
 */
class RecordedHours(days: List<RecordingDay>, private val format: TimeFormat, private val fetchedAt: Double) {
    private val hours = HashSet<String>()

    init {
        for (day in days) {
            val date = runCatching { LocalDate.parse(day.day) }.getOrNull() ?: continue
            for (h in day.hours) {
                val hour = h.hour.toIntOrNull()?.takeIf { it in 0..23 } ?: continue
                if (h.duration > 0) hours += "${date}T$hour"
            }
        }
    }

    /** False only when the summary shows nothing recorded in [t]'s hour (the last 2 h: always true). */
    fun mayBeRecorded(t: Double): Boolean {
        if (t > fetchedAt - RECENT_SEC) return true
        val l = format.local(t)
        return "${l.date}T${l.hour}" in hours
    }

    companion object {
        const val RECENT_SEC = 2 * 3600.0
    }
}

/** Index of object [id] in a grid of [sections] laid out as (header, objects...) per day; null: not there. */
fun eventIndex(sections: List<EventSection>, id: String): Int? {
    var index = 0
    for (section in sections) {
        index++ // the day header
        val i = section.items.indexOfFirst { it.id == id }
        if (i >= 0) return index + i
        index += section.items.size
    }
    return null
}

/**
 * Grid row key -> section index for the sticky day header: day headers ("h-<day key>") and
 * event ids; the footer ("footer") belongs to the last section.
 */
fun sectionIndexByKey(sections: List<EventSection>): Map<Any, Int> = HashMap<Any, Int>().apply {
    sections.forEachIndexed { i, s ->
        put("h-${s.key}", i)
        s.items.forEach { put(it.id, i) }
    }
    if (sections.isNotEmpty()) put("footer", sections.lastIndex)
}
