package at.co.netconsulting.geotracker.composables

import at.co.netconsulting.geotracker.data.EventWithTotalDistance
import java.time.DayOfWeek
import java.time.LocalDate

// Split at January 1 before grouping by ISO week. The same ISO week can span two year cards.
internal fun activitySummaryByYear(events: List<EventWithTotalDistance>): Map<Int, ActivityYearSummary> =
    events.groupBy { LocalDate.parse(it.eventDate).year }
        .mapValues { (_, yearEvents) -> ActivityYearSummary(yearEvents) }
        .toSortedMap(reverseOrder())

internal class ActivityYearSummary(private val events: List<EventWithTotalDistance>) {
    val totalKm = events.sumOf { it.totalDistance / 1000.0 }
    val weeks = events.groupBy { activityWeek(it.eventDate) }
        .map { (isoWeek, weekEvents) -> ActivityWeekSummary(isoWeek, weekEvents) }
        .sortedByDescending { it.start }

    fun activities(week: ActivityWeekSummary, sport: String, discipline: String? = null) =
        weeklyActivities(events, week.isoWeek, sport, discipline)
}

internal class ActivityWeekSummary(
    val isoWeek: Pair<Int, Int>,
    events: List<EventWithTotalDistance>
) {
    private val date = LocalDate.parse(events.first().eventDate)
    val start: LocalDate = date.with(DayOfWeek.MONDAY).coerceAtLeast(date.withDayOfYear(1))
    val end: LocalDate = date.with(DayOfWeek.SUNDAY).coerceAtMost(date.withDayOfYear(date.lengthOfYear()))
    val totalKm = events.sumOf { it.totalDistance / 1000.0 }
    val sportKm = events.groupBy { it.artOfSport }
        .mapValues { (_, sportEvents) -> sportEvents.sumOf { it.totalDistance / 1000.0 } }
    val disciplineKm = events.filter { it.disciplineDistances.isNotEmpty() }
        .groupBy { it.artOfSport }
        .mapValues { (_, sportEvents) ->
            sportEvents.flatMap { it.disciplineDistances.entries }
                .groupBy { it.key }
                .mapValues { (_, distances) -> distances.sumOf { it.value / 1000.0 } }
        }
}
