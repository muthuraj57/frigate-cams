package com.muthuraj.cams.recordings

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.offsetAt
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/** Labels in the device time zone (Frigate's summary is requested in it too). */
@OptIn(ExperimentalTime::class)
class TimeFormat(val zone: TimeZone = TimeZone.currentSystemDefault()) {
    fun local(t: Double): LocalDateTime = Instant.fromEpochMilliseconds((t * 1000).toLong()).toLocalDateTime(zone)

    fun offsetSec(t: Double): Int = zone.offsetAt(Instant.fromEpochSeconds(t.toLong())).totalSeconds

    fun hm(t: Double): String = local(t).let { "${two(it.hour)}:${two(it.minute)}" }
    fun hms(t: Double): String = local(t).let { "${two(it.hour)}:${two(it.minute)}:${two(it.second)}" }

    /** "Tue 16 Dec" */
    fun day(t: Double): String = local(t).let {
        "${DAYS[it.dayOfWeek.ordinal]} ${it.day} ${MONTHS[it.month.ordinal]}"
    }

    /** "16 Dec" (ruler labels at midnight) */
    fun shortDay(t: Double): String = local(t).let { "${it.day} ${MONTHS[it.month.ordinal]}" }

    fun isMidnight(t: Double): Boolean = local(t).let { it.hour == 0 && it.minute == 0 }

    fun dayKey(t: Double): String = local(t).date.toString()

    /** Unix seconds of [date] at [secondOfDay] local time. */
    fun timeOn(date: LocalDate, secondOfDay: Int): Double =
        LocalDateTime(date, LocalTime.fromSecondOfDay(secondOfDay.coerceIn(0, 86_399)))
            .toInstant(zone).toEpochMilliseconds() / 1000.0

    fun startOfDay(date: LocalDate): Double = date.atStartOfDayIn(zone).toEpochMilliseconds() / 1000.0

    fun secondOfDay(t: Double): Int = local(t).time.toSecondOfDay()

    private fun two(n: Int) = if (n < 10) "0$n" else "$n"

    private companion object {
        val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
        val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    }
}

/**
 * Where to start when the user picks [day] in the date picker: the same local time of day as
 * now on the timeline ([secondOfDay]) if that hour has recordings, else the start of the
 * latest recorded hour before it, else the first recorded hour of the day. Never after
 * [latest] (now minus a little).
 */
fun targetTimeForDay(day: RecordingDay, secondOfDay: Int, format: TimeFormat, latest: Double): Double {
    val date = LocalDate.parse(day.day)
    val hours = day.hours.filter { it.duration > 0 }.mapNotNull { it.hour.toIntOrNull() }.sorted()
    val wantedHour = secondOfDay / 3600
    val t = when {
        hours.isEmpty() || wantedHour in hours -> format.timeOn(date, secondOfDay)
        hours.any { it < wantedHour } -> format.timeOn(date, hours.last { it < wantedHour } * 3600)
        else -> format.timeOn(date, hours.first() * 3600)
    }
    return minOf(t, latest)
}

/**
 * First time at or after [t] in a local hour that has recordings, from the day summary
 * ([days] in [format]'s zone): the start of that hour, or [t] itself when [t] falls inside
 * one. null: no recorded hour ends after [t].
 */
fun nextRecordedTime(days: List<RecordingDay>, t: Double, format: TimeFormat): Double? {
    var best: Double? = null
    for (day in days) {
        val date = runCatching { LocalDate.parse(day.day) }.getOrNull() ?: continue
        for (h in day.hours) {
            if (h.duration <= 0) continue
            val hour = h.hour.toIntOrNull()?.takeIf { it in 0..23 } ?: continue
            val start = format.timeOn(date, hour * 3600)
            if (start + 3600 <= t) continue
            val candidate = maxOf(start, t)
            if (best == null || candidate < best) best = candidate
        }
    }
    return best
}
